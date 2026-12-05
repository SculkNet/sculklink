package net.sculknet.sculklink.signaling;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.api.SculkLinkException;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

final class RelayClient implements AutoCloseable {
    private static final long INITIAL_RECONNECT_MS = 2_000L;
    private static final long MAX_RECONNECT_MS = 30_000L;
    private static final long IDLE_LINGER_SECONDS = 60;
    private static final long TOKEN_MIN_VALIDITY_MS = 30_000L;
    private static final long TOKEN_ROTATE_EARLY_MS = 120_000L;
    private static final long TOKEN_MAX_LIFETIME_MS = 3_600_000L;
    private static final int MAX_TOKEN_CHARS = 2048;
    private static final int MAX_FRAME_BYTES = 16 * 1024;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final int MAX_QUEUED_FRAMES = 64;
    private static final long MAX_CLOCK_DIFFERENCE_MS = 120_000L;
    private static final int MAX_RECIPIENTS = 64;
    private static final int CLOSE_TOKEN_EXPIRED = 4401;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Pattern CHALLENGE = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    private record Token(String value, long expiresAt, UUID profileId, RelayEndpoint endpoint) {
        boolean usable(UUID currentProfileId, RelayEndpoint currentEndpoint) {
            return expiresAt - System.currentTimeMillis() > TOKEN_MIN_VALIDITY_MS
                && profileId.equals(currentProfileId)
                && endpoint.equals(currentEndpoint);
        }
    }

    private final HttpClient httpClient;
    private final Supplier<String> relayUrlSupplier;
    private final Supplier<UUID> localProfileIdSupplier;
    private final ProfileIdentity identity;
    private final BiConsumer<UUID, PeerMessage> onMessage;
    private final Set<String> activeLeases = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(daemon("SculkLink-Relay"));
    // A flood of messages is dropped, not stored.
    private final ThreadPoolExecutor dispatcher = new ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(MAX_QUEUED_FRAMES),
        daemon("SculkLink-Relay-Messages"),
        new ThreadPoolExecutor.DiscardPolicy());
    private final ReconnectBackoff reconnectBackoff = new ReconnectBackoff(executor, INITIAL_RECONNECT_MS, MAX_RECONNECT_MS);

    private final Object tokenLock = new Object();
    private Token token;
    private CompletableFuture<Token> tokenRequest;

    private volatile boolean closed;
    private volatile WebSocket webSocket;
    private volatile Token socketToken;
    private long connectGeneration;
    private CompletableFuture<Void> connectFuture;
    private ScheduledFuture<?> lingerTask;
    private ScheduledFuture<?> rotateTask;

    RelayClient(
        HttpClient httpClient,
        Supplier<String> relayUrlSupplier,
        Supplier<UUID> localProfileIdSupplier,
        ProfileIdentity identity,
        BiConsumer<UUID, PeerMessage> onMessage
    ) {
        this.httpClient = httpClient;
        this.relayUrlSupplier = relayUrlSupplier;
        this.localProfileIdSupplier = localProfileIdSupplier;
        this.identity = identity;
        this.onMessage = onMessage;
    }

    private static ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    CompletableFuture<Void> acquire(String lease) {
        if (closed || lease == null) {
            return CompletableFuture.completedFuture(null);
        }
        activeLeases.add(lease);
        CompletableFuture<Void> ready = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                cancel(lingerTask);
                lingerTask = null;
                connect(ready, false);
            });
        } catch (RejectedExecutionException e) {
            ready.complete(null);
        }
        return ready;
    }

    void release(String lease) {
        if (lease == null || !activeLeases.remove(lease) || !activeLeases.isEmpty()) {
            return;
        }
        try {
            executor.execute(() -> {
                if (!activeLeases.isEmpty()) {
                    return;
                }
                cancel(lingerTask);
                reconnectBackoff.cancel();
                lingerTask = executor.schedule(this::disconnectIfIdle, IDLE_LINGER_SECONDS, TimeUnit.SECONDS);
            });
        } catch (RejectedExecutionException e) {
            // The relay is closed.
        }
    }

    private static void cancel(ScheduledFuture<?> task) {
        if (task != null) {
            task.cancel(false);
        }
    }

    // Runs only on the relay executor.
    private boolean wanted() {
        return !closed && (!activeLeases.isEmpty() || lingerTask != null);
    }

    private void disconnectIfIdle() {
        if (!activeLeases.isEmpty()) {
            return;
        }
        lingerTask = null;
        connectGeneration++;
        reconnectBackoff.cancel();
        cancel(rotateTask);
        if (connectFuture != null) {
            connectFuture.complete(null);
            connectFuture = null;
        }
        WebSocket ws = webSocket;
        webSocket = null;
        socketToken = null;
        if (ws != null) {
            closeQuietly(ws, "idle");
            SculkLink.LOGGER.info("Closed the idle signaling relay WebSocket");
        }
    }

    private static boolean isOpen(WebSocket ws) {
        return ws != null && !ws.isOutputClosed() && !ws.isInputClosed();
    }

    // Relay executor only, one attempt at a time. replace swaps a socket whose token ends soon.
    private void connect(CompletableFuture<Void> readyFuture, boolean replace) {
        if (!wanted()) {
            complete(readyFuture);
            return;
        }
        Token current = socketToken;
        boolean sameAccount = current != null && current.profileId().equals(localProfileIdSupplier.get());
        if (!replace && sameAccount && isOpen(webSocket)) {
            complete(readyFuture);
            return;
        }
        if (connectFuture != null && !connectFuture.isDone()) {
            if (readyFuture != null) {
                connectFuture.whenComplete((v, err) -> {
                    if (err != null) {
                        readyFuture.completeExceptionally(err);
                    } else {
                        readyFuture.complete(null);
                    }
                });
            }
            return;
        }
        CompletableFuture<Void> attempt = readyFuture != null ? readyFuture : new CompletableFuture<>();
        connectFuture = attempt;
        openSocket(++connectGeneration, attempt, false);
    }

    private static void complete(CompletableFuture<Void> future) {
        if (future != null) {
            future.complete(null);
        }
    }

    private void openSocket(long generation, CompletableFuture<Void> attempt, boolean retried) {
        token().whenComplete((relayToken, tokenError) -> onExecutor(attempt, () -> {
            if (generation != connectGeneration || !wanted()) {
                attempt.complete(null);
                return;
            }
            if (tokenError != null) {
                failAttempt(attempt, tokenError);
                return;
            }
            try {
                httpClient.newWebSocketBuilder()
                    .connectTimeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + relayToken.value())
                    .buildAsync(relayToken.endpoint().webSocket("/v2/inbox/ws"), new Listener(relayToken))
                    .whenComplete((ws, err) -> {
                        try {
                            executor.execute(() -> onConnectResult(generation, attempt, relayToken, retried, ws, err));
                        } catch (RejectedExecutionException e) {
                            closeQuietly(ws, "shutdown");
                            attempt.complete(null);
                        }
                    });
            } catch (RuntimeException e) {
                failAttempt(attempt, e);
            }
        }));
    }

    private void onExecutor(CompletableFuture<Void> attempt, Runnable task) {
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            attempt.complete(null);
        }
    }

    private void failAttempt(CompletableFuture<Void> attempt, Throwable error) {
        SculkLinkException failure = Failures.toApiError(
            error, SculkLinkException.Reason.SIGNALING_UNAVAILABLE, "Could not reach the SculkLink relay");
        SculkLink.LOGGER.warn("Signaling relay connection failed: {}", failure.getMessage());
        attempt.completeExceptionally(failure);
        scheduleReconnect();
    }

    // Relay executor only. Close stale sockets, so no message arrives twice.
    private void onConnectResult(
        long generation, CompletableFuture<Void> attempt, Token relayToken, boolean retried, WebSocket ws, Throwable err
    ) {
        boolean current = generation == connectGeneration && wanted();
        if (err != null) {
            if (!current) {
                attempt.complete(null);
                return;
            }
            Throwable cause = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
            if (cause instanceof WebSocketHandshakeException handshake && handshake.getResponse().statusCode() == 401) {
                invalidate(relayToken);
                if (!retried) {
                    openSocket(generation, attempt, true);
                    return;
                }
            }
            failAttempt(attempt, cause);
            return;
        }
        if (!current) {
            closeQuietly(ws, "idle");
            attempt.complete(null);
            return;
        }
        WebSocket previous = webSocket;
        webSocket = ws;
        socketToken = relayToken;
        if (previous != null && previous != ws) {
            closeQuietly(previous, "replaced");
        }
        reconnectBackoff.reset();
        cancel(rotateTask);
        long delay = Math.max(TOKEN_MIN_VALIDITY_MS, relayToken.expiresAt() - System.currentTimeMillis() - TOKEN_ROTATE_EARLY_MS);
        rotateTask = executor.schedule(() -> rotate(ws, relayToken), delay, TimeUnit.MILLISECONDS);
        SculkLink.LOGGER.info("Connected to the signaling relay");
        attempt.complete(null);
    }

    private void rotate(WebSocket ws, Token relayToken) {
        if (webSocket == ws && wanted()) {
            invalidate(relayToken);
            connect(null, true);
        }
    }

    private static void closeQuietly(WebSocket ws, String reason) {
        if (ws == null) {
            return;
        }
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, reason);
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Error closing a relay WebSocket: {}", e.getMessage());
        }
    }

    private void scheduleReconnect() {
        if (closed || activeLeases.isEmpty()) {
            return;
        }
        reconnectBackoff.schedule(() -> connect(null, false));
    }

    private CompletableFuture<Token> token() {
        RelayEndpoint endpoint;
        try {
            endpoint = RelayEndpoint.parse(relayUrlSupplier.get());
        } catch (SculkLinkException e) {
            return CompletableFuture.failedFuture(e);
        }
        UUID profileId = localProfileIdSupplier.get();
        CompletableFuture<Token> request;
        synchronized (tokenLock) {
            if (token != null && token.usable(profileId, endpoint)) {
                return CompletableFuture.completedFuture(token);
            }
            if (tokenRequest != null && !tokenRequest.isDone()) {
                return tokenRequest;
            }
            request = new CompletableFuture<>();
            tokenRequest = request;
        }
        identity.prepare()
            .thenCompose(signer -> authenticate(endpoint, signer))
            .whenComplete((result, err) -> {
                if (err != null) {
                    request.completeExceptionally(err);
                    return;
                }
                synchronized (tokenLock) {
                    token = result;
                }
                request.complete(result);
            });
        return request;
    }

    private void invalidate(Token used) {
        synchronized (tokenLock) {
            if (token == used) {
                token = null;
            }
        }
    }

    private CompletableFuture<Token> authenticate(RelayEndpoint endpoint, ProfileIdentity.Signer signer) {
        HttpRequest challengeRequest = HttpRequest.newBuilder(endpoint.http("/v2/auth/challenge"))
            .timeout(REQUEST_TIMEOUT)
            .POST(HttpRequest.BodyPublishers.noBody())
            .build();
        return httpClient.sendAsync(challengeRequest, BoundedBodies.ofString(MAX_RESPONSE_BYTES))
            .thenCompose(response -> {
                requireStatus(response, 200);
                String challenge = JsonParser.parseString(response.body()).getAsJsonObject().get("challenge").getAsString();
                if (!CHALLENGE.matcher(challenge).matches()) {
                    throw new IllegalStateException("The relay sent an invalid challenge");
                }
                ProfileIdentity.Certificate certificate = signer.certificate();
                String signed = "sculklink-relay-auth-v2\n" + endpoint.origin() + "\n" + challenge + "\n" + signer.profileId();
                JsonObject body = new JsonObject();
                body.addProperty("profileId", signer.profileId().toString());
                body.addProperty("keyExpiresAt", certificate.expiresAt());
                body.addProperty("publicKey", WireFields.encode(certificate.publicKey()));
                body.addProperty("keySignature", WireFields.encode(certificate.keySignature()));
                body.addProperty("challenge", challenge);
                body.addProperty("signature", WireFields.encode(signer.sign(signed.getBytes(StandardCharsets.UTF_8))));
                HttpRequest sessionRequest = HttpRequest.newBuilder(endpoint.http("/v2/auth/session"))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                    .build();
                return httpClient.sendAsync(sessionRequest, BoundedBodies.ofString(MAX_RESPONSE_BYTES));
            })
            .thenApply(response -> {
                requireStatus(response, 200);
                JsonObject result = JsonParser.parseString(response.body()).getAsJsonObject();
                String value = result.get("token").getAsString();
                if (value.length() > MAX_TOKEN_CHARS || !TOKEN.matcher(value).matches()) {
                    throw new IllegalStateException("The relay sent an invalid token");
                }
                long expiresAt = Math.min(result.get("expiresAt").getAsLong(), System.currentTimeMillis() + TOKEN_MAX_LIFETIME_MS);
                return new Token(value, expiresAt, signer.profileId(), endpoint);
            });
    }

    private static void requireStatus(HttpResponse<?> response, int expected) {
        int code = response.statusCode();
        if (code == expected) {
            return;
        }
        String message = switch (code) {
            case 401 -> "The relay did not accept this account";
            case 410 -> "SculkLink update required";
            case 429 -> "The relay rate limit was reached. Wait a moment and try again";
            default -> "The relay returned HTTP " + code;
        };
        throw new SculkLinkException(
            code == 401 ? SculkLinkException.Reason.AUTH_FAILED : SculkLinkException.Reason.SIGNALING_UNAVAILABLE, message);
    }

    private CompletableFuture<HttpResponse<String>> authorized(Function<RelayEndpoint, HttpRequest.Builder> request, boolean retried) {
        return token().thenCompose(relayToken -> {
            HttpRequest built = request.apply(relayToken.endpoint())
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + relayToken.value())
                .build();
            return httpClient.sendAsync(built, BoundedBodies.ofString(MAX_RESPONSE_BYTES)).thenCompose(response -> {
                if (response.statusCode() != 401) {
                    return CompletableFuture.completedFuture(response);
                }
                invalidate(relayToken);
                return retried ? CompletableFuture.completedFuture(response) : authorized(request, true);
            });
        });
    }

    CompletableFuture<Void> send(Collection<UUID> targets, PeerMessage message) {
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("The relay is closed"));
        }
        try {
            String text = message.encode();
            if (text.getBytes(StandardCharsets.UTF_8).length > PeerMessage.MAX_BODY_BYTES) {
                throw new IllegalArgumentException("The signaling message is too long");
            }
            Set<UUID> unique = new LinkedHashSet<>(targets);
            unique.remove(localProfileIdSupplier.get());
            List<UUID> recipients = new ArrayList<>(unique);
            List<CompletableFuture<Void>> sends = new ArrayList<>();
            for (int from = 0; from < recipients.size(); from += MAX_RECIPIENTS) {
                JsonArray to = new JsonArray();
                recipients.subList(from, Math.min(recipients.size(), from + MAX_RECIPIENTS))
                    .forEach(id -> to.add(id.toString()));
                JsonObject body = new JsonObject();
                body.add("to", to);
                body.addProperty("body", text);
                String json = body.toString();
                sends.add(authorized(endpoint -> HttpRequest.newBuilder(endpoint.http("/v2/send"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)), false)
                    .thenAccept(response -> requireStatus(response, 202)));
            }
            return CompletableFuture.allOf(sends.toArray(new CompletableFuture[0]));
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    CompletableFuture<JsonArray> turnServers() {
        return authorized(endpoint -> HttpRequest.newBuilder(endpoint.http("/v2/turn"))
            .POST(HttpRequest.BodyPublishers.noBody()), false)
            .thenApply(response -> {
                requireStatus(response, 200);
                return JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonArray("iceServers");
            });
    }

    private void handleFrame(String frame, UUID inbox) {
        try {
            Map<String, Object> event = StrictJson.parseObject(frame);
            if (!"message".equals(event.get("event"))) {
                return;
            }
            String from = WireFields.string(event, "from");
            long ts = WireFields.number(event, "ts");
            if (!UUID_TEXT.matcher(from).matches() || Math.abs(System.currentTimeMillis() - ts) > MAX_CLOCK_DIFFERENCE_MS) {
                return;
            }
            UUID sender = UUID.fromString(from);
            if (sender.equals(inbox) || !inbox.equals(localProfileIdSupplier.get())) {
                return;
            }
            onMessage.accept(sender, PeerMessage.decode(WireFields.string(event, "body")));
        } catch (IllegalArgumentException e) {
            SculkLink.LOGGER.debug("Ignoring an invalid relay message");
        } catch (RuntimeException e) {
            SculkLink.LOGGER.warn("Failed to process a relay message", e);
        }
    }

    @Override
    public void close() {
        closed = true;
        reconnectBackoff.cancel();
        WebSocket ws = webSocket;
        webSocket = null;
        closeQuietly(ws, "shutdown");
        executor.shutdownNow();
        dispatcher.shutdownNow();
    }

    private final class Listener implements WebSocket.Listener {
        private final Token relayToken;
        private final StringBuilder buffer = new StringBuilder();
        private boolean oversized;

        Listener(Token relayToken) {
            this.relayToken = relayToken;
        }

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            if (!oversized && buffer.length() + data.length() <= MAX_FRAME_BYTES) {
                buffer.append(data);
            } else {
                oversized = true;
                buffer.setLength(0);
            }
            if (last) {
                if (!oversized) {
                    String frame = buffer.toString();
                    if (frame.getBytes(StandardCharsets.UTF_8).length <= MAX_FRAME_BYTES) {
                        dispatcher.execute(() -> handleFrame(frame, relayToken.profileId()));
                    }
                }
                buffer.setLength(0);
                oversized = false;
            }
            // Request the next frame only after this one is queued or dropped.
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            if (statusCode == CLOSE_TOKEN_EXPIRED) {
                invalidate(relayToken);
            }
            onSocketEnded(ws);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            onSocketEnded(ws);
        }

        // A closed stale socket must not start a reconnect.
        private void onSocketEnded(WebSocket ws) {
            if (closed) {
                return;
            }
            try {
                executor.execute(() -> {
                    if (webSocket == ws) {
                        webSocket = null;
                        socketToken = null;
                        scheduleReconnect();
                    }
                });
            } catch (RejectedExecutionException e) {
                // The relay is closed.
            }
        }
    }
}
