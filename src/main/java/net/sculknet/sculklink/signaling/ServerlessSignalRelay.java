package net.sculknet.sculklink.signaling;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.config.SculkLinkConfig;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class ServerlessSignalRelay implements AutoCloseable {
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final long INITIAL_RECONNECT_MS = 2_000L;
    private static final long MAX_RECONNECT_MS = 30_000L;

    private final HttpClient httpClient;
    private final Supplier<String> relayBaseUrlSupplier;
    private final Supplier<UUID> localProfileIdSupplier;
    private final BiConsumer<UUID, P2pSignalMessage> onSignal;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, byte[]> sessionKeys = new ConcurrentHashMap<>();
    private final Set<String> activeLeases = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-Relay");
        t.setDaemon(true);
        return t;
    });

    private final ReconnectBackoff reconnectBackoff = new ReconnectBackoff(executor, INITIAL_RECONNECT_MS, MAX_RECONNECT_MS);

    private volatile boolean closed;
    private volatile WebSocket webSocket;
    private volatile CompletableFuture<Void> connectFuture;
    // Relay executor only. A connection result from an older generation is closed.
    private long connectGeneration;

    public ServerlessSignalRelay(
        HttpClient httpClient,
        Supplier<String> relayBaseUrlSupplier,
        Supplier<UUID> localProfileIdSupplier,
        BiConsumer<UUID, P2pSignalMessage> onSignal
    ) {
        this.httpClient = httpClient;
        this.relayBaseUrlSupplier = relayBaseUrlSupplier;
        this.localProfileIdSupplier = localProfileIdSupplier;
        this.onSignal = onSignal;
    }

    public CompletableFuture<Void> acquire(String lease) {
        if (closed || lease == null) {
            return CompletableFuture.completedFuture(null);
        }
        activeLeases.add(lease);
        return ensureConnected();
    }

    public void release(String lease) {
        if (lease == null) {
            return;
        }
        activeLeases.remove(lease);
        if (activeLeases.isEmpty()) {
            executor.execute(this::disconnectIfIdle);
        }
    }

    private CompletableFuture<Void> ensureConnected() {
        WebSocket existing = webSocket;
        if (existing != null && !existing.isOutputClosed() && !existing.isInputClosed()) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> ready = new CompletableFuture<>();
        try {
            executor.execute(() -> connectInternal(ready));
        } catch (RejectedExecutionException e) {
            ready.complete(null);
        }
        return ready;
    }

    private void disconnectIfIdle() {
        if (!activeLeases.isEmpty()) {
            return;
        }
        connectGeneration++;
        reconnectBackoff.cancel();
        CompletableFuture<Void> inFlight = connectFuture;
        if (inFlight != null && !inFlight.isDone()) {
            inFlight.complete(null);
        }
        connectFuture = null;
        WebSocket ws = webSocket;
        webSocket = null;
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "idle");
                SculkLink.LOGGER.info("Closed idle serverless P2P signal relay WebSocket");
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Error closing idle relay WebSocket: {}", e.getMessage());
            }
        }
    }

    public void registerSessionKey(String sessionId, byte[] aesKey) {
        if (sessionId != null && aesKey != null && aesKey.length == 32) {
            sessionKeys.put(sessionId, aesKey.clone());
        }
    }

    public void clearSessionKey(String sessionId) {
        if (sessionId != null) {
            sessionKeys.remove(sessionId);
        }
    }

    public CompletableFuture<Void> send(UUID targetProfileId, P2pSignalMessage message) {
        UUID myId = localProfileIdSupplier.get();
        if (myId == null || targetProfileId == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Missing profile ID for signaling"));
        }
        try {
            String baseUrl = normalizeBaseUrl(relayBaseUrlSupplier.get());
            String topic = topicFor(targetProfileId);
            String plainJson = message.toJson().toString();

            byte[] sessionKey = message.requiresSessionKey() && message.sessionId() != null
                ? sessionKeys.get(message.sessionId())
                : null;
            if (message.requiresSessionKey() && sessionKey == null) {
                return CompletableFuture.failedFuture(new IllegalStateException("Refusing unauthenticated WebRTC signal " + message.type()));
            }
            byte[] keyBytes = sessionKey != null ? sessionKey : pairKey(myId, targetProfileId);
            String encrypted = encryptPayload(keyBytes, plainJson);

            JsonObject envelope = new JsonObject();
            envelope.addProperty("f", myId.toString());
            if (sessionKey != null) {
                envelope.addProperty("s", message.sessionId());
            }
            envelope.addProperty("p", encrypted);

            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/" + topic))
                .timeout(Duration.ofSeconds(10))
                .header("Cache", "no")
                .header("Content-Type", "text/plain; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(envelope.toString(), StandardCharsets.UTF_8))
                .build();

            return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenAccept(resp -> {
                    int code = resp.statusCode();
                    if (code == 429) {
                        SculkLink.LOGGER.warn("Serverless signal relay POST {} returned HTTP 429", message.type());
                        throw new IllegalStateException("Signal relay rate limited (HTTP 429); wait a moment and try again");
                    }
                    if (code < 200 || code >= 300) {
                        SculkLink.LOGGER.warn("Serverless signal relay POST {} returned HTTP {}", message.type(), code);
                        throw new IllegalStateException("Signal relay rejected the message (HTTP " + code + ")");
                    }
                });
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    // Runs only on the relay executor, one attempt at a time.
    private void connectInternal(CompletableFuture<Void> readyFuture) {
        if (closed || activeLeases.isEmpty()) {
            if (readyFuture != null) {
                readyFuture.complete(null);
            }
            return;
        }
        WebSocket existing = webSocket;
        if (existing != null && !existing.isOutputClosed() && !existing.isInputClosed()) {
            if (readyFuture != null) {
                readyFuture.complete(null);
            }
            return;
        }
        CompletableFuture<Void> inFlight = connectFuture;
        if (inFlight != null && !inFlight.isDone()) {
            if (readyFuture != null) {
                inFlight.whenComplete((v, err) -> {
                    if (err != null) {
                        readyFuture.completeExceptionally(err);
                    } else {
                        readyFuture.complete(null);
                    }
                });
            }
            return;
        }
        UUID myId = localProfileIdSupplier.get();
        if (myId == null) {
            if (readyFuture != null) {
                readyFuture.complete(null);
            }
            scheduleReconnect();
            return;
        }
        CompletableFuture<Void> attempt = readyFuture != null ? readyFuture : new CompletableFuture<>();
        connectFuture = attempt;
        long generation = ++connectGeneration;
        try {
            String baseUrl = normalizeBaseUrl(relayBaseUrlSupplier.get());
            String wsBase = baseUrl.startsWith("https://")
                ? "wss://" + baseUrl.substring("https://".length())
                : (baseUrl.startsWith("http://") ? "ws://" + baseUrl.substring("http://".length()) : baseUrl);
            String wsUrl = wsBase + "/" + topicFor(myId) + "/ws";

            httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(URI.create(wsUrl), new RelayWsListener())
                .whenComplete((ws, err) -> {
                    try {
                        executor.execute(() -> onConnectResult(generation, attempt, ws, err));
                    } catch (RejectedExecutionException e) {
                        closeQuietly(ws, "shutdown");
                        attempt.complete(null);
                    }
                });
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to connect to serverless signal relay", e);
            attempt.completeExceptionally(e);
            scheduleReconnect();
        }
    }

    // Relay executor only. Close stale sockets, so no message arrives twice.
    private void onConnectResult(long generation, CompletableFuture<Void> attempt, WebSocket ws, Throwable err) {
        boolean current = generation == connectGeneration && !closed && !activeLeases.isEmpty();
        if (err != null) {
            if (current) {
                SculkLink.LOGGER.warn("Serverless signal relay WebSocket failed: {}", err.getMessage());
                attempt.completeExceptionally(err);
                scheduleReconnect();
            } else {
                attempt.complete(null);
            }
            return;
        }
        WebSocket existing = webSocket;
        boolean existingOpen = existing != null && !existing.isOutputClosed() && !existing.isInputClosed();
        if (!current || existingOpen) {
            closeQuietly(ws, "idle");
            attempt.complete(null);
            return;
        }
        webSocket = ws;
        reconnectBackoff.reset();
        SculkLink.LOGGER.info("Connected to serverless P2P signal relay");
        attempt.complete(null);
    }

    private static void closeQuietly(WebSocket ws, String reason) {
        if (ws == null) {
            return;
        }
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, reason);
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Error closing unused relay WebSocket: {}", e.getMessage());
        }
    }

    private void scheduleReconnect() {
        if (closed || activeLeases.isEmpty()) {
            return;
        }
        reconnectBackoff.schedule(() -> connectInternal(null));
    }

    private void handleIncomingEvent(String rawText) {
        UUID myId = localProfileIdSupplier.get();
        if (myId == null) {
            return;
        }
        try {
            JsonElement parsed = JsonParser.parseString(rawText);
            if (!parsed.isJsonObject()) {
                return;
            }
            JsonObject eventObj = parsed.getAsJsonObject();
            String eventType = eventObj.has("event") && !eventObj.get("event").isJsonNull()
                ? eventObj.get("event").getAsString()
                : "";
            if (!"message".equals(eventType) || !eventObj.has("message") || eventObj.get("message").isJsonNull()) {
                return;
            }
            JsonElement innerEl = JsonParser.parseString(eventObj.get("message").getAsString());
            if (!innerEl.isJsonObject()) {
                return;
            }
            JsonObject envelope = innerEl.getAsJsonObject();
            if (!envelope.has("f") || !envelope.has("p")) {
                return;
            }
            UUID fromProfileId = UUID.fromString(envelope.get("f").getAsString());
            if (fromProfileId.equals(myId)) {
                return;
            }
            boolean usedSessionKey = envelope.has("s") && !envelope.get("s").isJsonNull();
            byte[] keyBytes;
            if (usedSessionKey) {
                String envelopeSessionId = envelope.get("s").getAsString();
                keyBytes = sessionKeys.get(envelopeSessionId);
                if (keyBytes == null) {
                    return;
                }
            } else {
                keyBytes = pairKey(myId, fromProfileId);
            }
            String decryptedJson = decryptPayload(keyBytes, envelope.get("p").getAsString());
            JsonObject signalObj = JsonParser.parseString(decryptedJson).getAsJsonObject();
            P2pSignalMessage signal = P2pSignalMessage.fromJson(signalObj);
            if (signal.requiresSessionKey() && !usedSessionKey) {
                SculkLink.LOGGER.warn("Rejected unauthenticated {} signal from {}", signal.type(), fromProfileId);
                return;
            }
            onSignal.accept(fromProfileId, signal);
        } catch (Exception e) {
            SculkLink.LOGGER.debug("Ignoring invalid serverless signal frame: {}", e.getMessage());
        }
    }

    private String encryptPayload(byte[] keyBytes, String plainJson) throws Exception {
        byte[] compressed = gzip(plainJson.getBytes(StandardCharsets.UTF_8));
        byte[] iv = new byte[GCM_IV_LEN];
        random.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] ciphertext = cipher.doFinal(compressed);
        byte[] out = new byte[iv.length + ciphertext.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ciphertext, 0, out, iv.length, ciphertext.length);
        return Base64.getEncoder().encodeToString(out);
    }

    private static String decryptPayload(byte[] keyBytes, String b64) throws Exception {
        byte[] raw = Base64.getDecoder().decode(b64);
        if (raw.length <= GCM_IV_LEN) {
            throw new IllegalArgumentException("Encrypted payload too short");
        }
        byte[] iv = new byte[GCM_IV_LEN];
        System.arraycopy(raw, 0, iv, 0, GCM_IV_LEN);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] compressed = cipher.doFinal(raw, GCM_IV_LEN, raw.length - GCM_IV_LEN);
        return new String(gunzip(compressed), StandardCharsets.UTF_8);
    }

    private static byte[] pairKey(UUID a, UUID b) throws Exception {
        String s1 = a.toString().toLowerCase();
        String s2 = b.toString().toLowerCase();
        String ordered = s1.compareTo(s2) <= 0 ? (s1 + ":" + s2) : (s2 + ":" + s1);
        return MessageDigest.getInstance("SHA-256")
            .digest(("sculklink:pair:v1:" + ordered).getBytes(StandardCharsets.UTF_8));
    }

    private static String topicFor(UUID profileId) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256")
            .digest(("sculklink:inbox:v1:" + profileId.toString().toLowerCase()).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder("sculklink-v1-");
        for (int i = 0; i < 12; i++) {
            hex.append(String.format("%02x", hash[i]));
        }
        return hex.toString();
    }

    private static byte[] gzip(byte[] input) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(input);
        }
        return baos.toByteArray();
    }

    private static byte[] gunzip(byte[] input) throws Exception {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(input))) {
            return gz.readAllBytes();
        }
    }

    private static String normalizeBaseUrl(String raw) {
        String url = (raw == null || raw.isBlank()) ? SculkLinkConfig.DEFAULT_SIGNAL_RELAY_URL : raw.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    @Override
    public void close() {
        closed = true;
        reconnectBackoff.cancel();
        WebSocket ws = webSocket;
        webSocket = null;
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Error closing relay WebSocket during shutdown: {}", e.getMessage());
            }
        }
        executor.shutdownNow();
    }

    private final class RelayWsListener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String full = buffer.toString();
                buffer.setLength(0);
                executor.execute(() -> handleIncomingEvent(full));
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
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
                        scheduleReconnect();
                    }
                });
            } catch (RejectedExecutionException e) {
                // The relay is closed.
            }
        }
    }
}
