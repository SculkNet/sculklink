package net.sculknet.sculklink.signaling;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.onvoid.webrtc.RTCIceServer;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.DiscoveryClient;
import net.sculknet.sculklink.mojang.FriendModels.FriendDto;
import net.sculknet.sculklink.mojang.FriendModels.FriendUpdate;
import net.sculknet.sculklink.mojang.FriendModels.FriendUpdateType;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatus;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatusDto;
import net.sculknet.sculklink.mojang.FriendsApiClient;
import net.minecraft.client.Minecraft;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class SignalingClient implements AutoCloseable {
    private static final String HEADER_AUTH = "x-mojangauth";
    private static final String HEADER_SESSION_ID = "Session-Id";
    private static final String HEADER_REQUEST_ID = "Request-Id";

    private static final String METHOD_PING = "System_Ping_v1_0";
    private static final String METHOD_PONG = "System_Pong_v1_0";
    private static final String METHOD_PRESENCE_UPDATED = "Java_PresenceUpdated_v1_0";
    private static final String METHOD_FRIENDS_UPDATED = "Java_FriendsUpdated_v1_0";
    private static final String METHOD_SEND_CLIENT_MSG = "Signaling_SendClientMessage_v1_0";
    private static final String METHOD_RECEIVE_MESSAGE = "Signaling_ReceiveMessage_v1_0";

    private static final long INITIAL_RECONNECT_MS = 2_000L;
    private static final long MAX_RECONNECT_MS = 60_000L;

    private final HttpClient httpClient;
    private final DiscoveryClient discovery;
    private final Supplier<String> tokenSupplier;
    private final Supplier<UUID> localProfileIdSupplier;
    private final ServerlessSignalRelay serverlessRelay;
    private final Supplier<String> relayUrlSupplier;
    private final String sessionId = UUID.randomUUID().toString();
    private final String requestId = UUID.randomUUID().toString();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-Signaling");
        t.setDaemon(true);
        return t;
    });

    private final List<Consumer<PresenceStatusDto>> presenceListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<FriendUpdate>> friendListeners = new CopyOnWriteArrayList<>();
    private final List<BiConsumer<UUID, P2pSignalMessage>> peerSignalListeners = new CopyOnWriteArrayList<>();
    private final Map<String, CompletableFuture<JsonElement>> pendingRequests = new ConcurrentHashMap<>();

    private final ReconnectBackoff reconnectBackoff = new ReconnectBackoff(executor, INITIAL_RECONNECT_MS, MAX_RECONNECT_MS);

    private volatile boolean closed;
    private volatile boolean authRejected;
    private volatile WebSocket webSocket;
    private volatile Duration pingInterval = Duration.ofSeconds(50);
    private volatile CachedTurn cachedTurn;
    private ScheduledFuture<?> pingTask;

    public SignalingClient(
        HttpClient httpClient,
        DiscoveryClient discovery,
        Supplier<String> tokenSupplier,
        Supplier<String> relayUrlSupplier,
        Supplier<UUID> localProfileIdSupplier
    ) {
        this.httpClient = httpClient;
        this.discovery = discovery;
        this.tokenSupplier = tokenSupplier;
        this.localProfileIdSupplier = localProfileIdSupplier;
        this.relayUrlSupplier = relayUrlSupplier;
        this.serverlessRelay = new ServerlessSignalRelay(
            httpClient,
            relayUrlSupplier,
            localProfileIdSupplier,
            (fromProfileId, msg) -> {
                for (BiConsumer<UUID, P2pSignalMessage> listener : peerSignalListeners) {
                    listener.accept(fromProfileId, msg);
                }
            }
        );
    }

    public void addPresenceListener(Consumer<PresenceStatusDto> listener) {
        presenceListeners.add(listener);
    }

    public void addFriendListener(Consumer<FriendUpdate> listener) {
        friendListeners.add(listener);
    }

    public void addPeerSignalListener(BiConsumer<UUID, P2pSignalMessage> listener) {
        peerSignalListeners.add(listener);
    }

    public boolean isConnected() {
        WebSocket ws = webSocket;
        return ws != null && !ws.isOutputClosed() && !ws.isInputClosed();
    }

    public void start() {
        if (closed || authRejected) {
            return;
        }
        executor.execute(this::connectInternal);
    }

    public CompletableFuture<Void> acquireRelay(String lease) {
        return serverlessRelay.acquire(lease);
    }

    public void releaseRelay(String lease) {
        serverlessRelay.release(lease);
    }

    public CompletableFuture<Void> sendClientMessage(UUID targetProfileId, P2pSignalMessage message) {
        return serverlessRelay.send(targetProfileId, message);
    }

    public void registerSessionKey(String sessionId, byte[] aesKey) {
        serverlessRelay.registerSessionKey(sessionId, aesKey);
    }

    public void clearSessionKey(String sessionId) {
        serverlessRelay.clearSessionKey(sessionId);
    }

    public HttpClient getHttpClient() {
        return httpClient;
    }

    public String getAccessToken() {
        return tokenSupplier.get();
    }

    public UUID getLocalProfileId() {
        return localProfileIdSupplier.get();
    }

    public CompletableFuture<RTCIceServer> requestTurnAuth() {
        CachedTurn cached = cachedTurn;
        if (cached != null && Instant.now().isBefore(cached.expiresAt().minusSeconds(60))) {
            return CompletableFuture.completedFuture(cached.iceServer());
        }
        try {
            String base = relayUrlSupplier.get().replaceAll("/+$", "");
            URI relay = URI.create(base);
            if (!"https".equalsIgnoreCase(relay.getScheme()) || relay.getHost() == null) {
                throw new IllegalStateException("TURN authentication requires an HTTPS relay URL");
            }
            String username = Minecraft.getInstance().getUser().getName();
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/turn-challenge"))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
            return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenCompose(response -> {
                    if (response.statusCode() != 200) {
                        throw new IllegalStateException("TURN challenge endpoint returned HTTP " + response.statusCode());
                    }
                    String challenge = JsonParser.parseString(response.body()).getAsJsonObject().get("challenge").getAsString();
                    if (!challenge.matches("[0-9a-f]{32}")) {
                        throw new IllegalStateException("Invalid TURN challenge");
                    }
                    return P2pSessionCrypto.submitMojangJoinProof(httpClient, tokenSupplier.get(), localProfileIdSupplier.get(), challenge)
                        .thenCompose(ignored -> {
                            JsonObject body = new JsonObject();
                            body.addProperty("challenge", challenge);
                            body.addProperty("username", username);
                            HttpRequest credentials = HttpRequest.newBuilder(URI.create(base + "/turn-credentials"))
                                .timeout(Duration.ofSeconds(15))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                                .build();
                            return httpClient.sendAsync(credentials, HttpResponse.BodyHandlers.ofString());
                        });
                })
                .thenApply(response -> {
                    if (response.statusCode() != 200) {
                        throw new IllegalStateException("TURN credential endpoint returned HTTP " + response.statusCode());
                    }
                    JsonArray servers = JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonArray("iceServers");
                    for (JsonElement element : servers) {
                        JsonObject server = element.getAsJsonObject();
                        if (!server.has("username") || !server.has("credential")) continue;
                        RTCIceServer ice = new RTCIceServer();
                        ice.username = server.get("username").getAsString();
                        ice.password = server.get("credential").getAsString();
                        for (JsonElement url : server.getAsJsonArray("urls")) {
                            String value = url.getAsString();
                            if (value.startsWith("turn:") || value.startsWith("turns:")) ice.urls.add(value);
                        }
                        if (!ice.urls.isEmpty()) {
                            cachedTurn = new CachedTurn(ice, Instant.now().plusSeconds(82800));
                            return ice;
                        }
                    }
                    throw new IllegalStateException("TURN credential response has no TURN servers");
                });
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private void connectInternal() {
        if (closed || authRejected) {
            return;
        }
        String token = tokenSupplier.get();
        if (!FriendsApiClient.isValidToken(token)) {
            SculkLink.LOGGER.debug("Skipping Mojang signaling connection: no valid Minecraft session token");
            return;
        }
        try {
            DiscoveryClient.Endpoints endpoints = discovery.getEndpoints();
            HttpRequest configRequest = HttpRequest.newBuilder(URI.create(endpoints.signalingConfiguration()))
                .timeout(Duration.ofSeconds(10))
                .header(HEADER_AUTH, token)
                .header(HEADER_SESSION_ID, sessionId)
                .header(HEADER_REQUEST_ID, requestId)
                .GET()
                .build();

            HttpResponse<String> configResp = httpClient.send(configRequest, HttpResponse.BodyHandlers.ofString());
            if (configResp.statusCode() == 401 || configResp.statusCode() == 403) {
                authRejected = true;
                SculkLink.LOGGER.warn("Mojang signaling authentication rejected (HTTP {})", configResp.statusCode());
                return;
            }
            if (configResp.statusCode() != 200) {
                SculkLink.LOGGER.warn("Mojang signaling configuration returned HTTP {}", configResp.statusCode());
                scheduleReconnect();
                return;
            }

            JsonObject root = JsonParser.parseString(configResp.body()).getAsJsonObject();
            JsonObject result = root.getAsJsonObject("result");
            if (result == null || !result.has("signalingUri")) {
                SculkLink.LOGGER.warn("Mojang signaling configuration missing signalingUri");
                scheduleReconnect();
                return;
            }
            String signalingUri = result.get("signalingUri").getAsString();
            if (result.has("pingFrequency") && !result.get("pingFrequency").isJsonNull()) {
                pingInterval = parsePingDuration(result.get("pingFrequency").getAsString());
            }

            String connectUriStr = endpoints.signalingConnectTemplate().replace("{signalingUri}", signalingUri);
            URI connectUri = URI.create(connectUriStr);
            if (!"wss".equalsIgnoreCase(connectUri.getScheme())) {
                SculkLink.LOGGER.warn("Refusing non-WSS signaling URI: {}", connectUriStr);
                return;
            }

            httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .header(HEADER_AUTH, token)
                .header(HEADER_SESSION_ID, sessionId)
                .header(HEADER_REQUEST_ID, requestId)
                .buildAsync(connectUri, new WsListener())
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        SculkLink.LOGGER.warn("Mojang signaling WebSocket connection failed: {}", err.getMessage());
                        scheduleReconnect();
                    } else {
                        this.webSocket = ws;
                        reconnectBackoff.reset();
                        SculkLink.LOGGER.info("Connected to Mojang signaling service");
                        startPingLoop(ws);
                    }
                });
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to connect to Mojang signaling service", e);
            scheduleReconnect();
        }
    }

    private void startPingLoop(WebSocket ws) {
        cancelPing();
        long seconds = Math.max(5L, pingInterval.toSeconds());
        pingTask = executor.scheduleAtFixedRate(() -> {
            if (closed || ws.isOutputClosed()) {
                return;
            }
            sendNotification(ws, METHOD_PING, null);
        }, seconds, seconds, TimeUnit.SECONDS);
    }

    private void cancelPing() {
        ScheduledFuture<?> task = pingTask;
        if (task != null) {
            task.cancel(false);
            pingTask = null;
        }
    }

    private void scheduleReconnect() {
        if (closed || authRejected) {
            return;
        }
        reconnectBackoff.schedule(this::connectInternal);
    }

    private CompletableFuture<Void> sendNotification(WebSocket ws, String method, JsonElement params) {
        JsonObject envelope = new JsonObject();
        envelope.addProperty("jsonrpc", "2.0");
        envelope.addProperty("method", method);
        if (params != null) {
            envelope.add("params", params);
        }
        return ws.sendText(envelope.toString(), true).thenApply(ignored -> null);
    }

    private CompletableFuture<JsonElement> sendRequest(WebSocket ws, String method, JsonElement params) {
        String id = UUID.randomUUID().toString();
        CompletableFuture<JsonElement> future = new CompletableFuture<>();
        pendingRequests.put(id, future);
        future.orTimeout(10, TimeUnit.SECONDS).whenComplete((res, err) -> pendingRequests.remove(id));

        JsonObject envelope = new JsonObject();
        envelope.addProperty("jsonrpc", "2.0");
        envelope.addProperty("id", id);
        envelope.addProperty("method", method);
        if (params != null) {
            envelope.add("params", params);
        }
        ws.sendText(envelope.toString(), true).whenComplete((ignored, err) -> {
            if (err != null) {
                pendingRequests.remove(id);
                future.completeExceptionally(err);
            }
        });
        return future;
    }

    private void sendResult(WebSocket ws, JsonElement id, JsonElement result) {
        JsonObject envelope = new JsonObject();
        envelope.addProperty("jsonrpc", "2.0");
        envelope.add("id", id);
        envelope.add("result", result == null ? new JsonObject() : result);
        ws.sendText(envelope.toString(), true);
    }

    private void handleIncomingJson(WebSocket ws, String rawText) {
        try {
            JsonElement parsed = JsonParser.parseString(rawText);
            if (!parsed.isJsonObject()) {
                return;
            }
            JsonObject msg = parsed.getAsJsonObject();

            if (!msg.has("method") && msg.has("id") && msg.get("id").isJsonPrimitive()) {
                String respId = msg.get("id").getAsString();
                CompletableFuture<JsonElement> pending = pendingRequests.remove(respId);
                if (msg.has("error") && msg.get("error").isJsonObject()) {
                    String errText = msg.get("error").toString();
                    if (errText.contains("-32601")) {
                        SculkLink.LOGGER.debug("Mojang signaling JSON-RPC method unavailable: {}", errText);
                    } else {
                        SculkLink.LOGGER.warn("Mojang signaling JSON-RPC error: {}", errText);
                    }
                    if (pending != null) {
                        pending.completeExceptionally(new IllegalStateException(errText));
                    }
                } else if (pending != null) {
                    pending.complete(msg.has("result") ? msg.get("result") : JsonNull.INSTANCE);
                }
                return;
            }

            if (!msg.has("method") || !msg.get("method").isJsonPrimitive()) {
                return;
            }
            String method = msg.get("method").getAsString();
            JsonElement id = msg.get("id");
            JsonElement params = msg.get("params");

            switch (method) {
                case METHOD_PONG -> {
                }
                case METHOD_PING -> sendNotification(ws, METHOD_PONG, null);
                case METHOD_PRESENCE_UPDATED -> {
                    JsonObject obj = unwrapParamsObject(params);
                    if (obj != null) {
                        UUID profileId = FriendsApiClient.parseUuid(obj.get("profileId"));
                        UUID pmid = FriendsApiClient.parseUuid(obj.get("pmid"));
                        PresenceStatus status = PresenceStatus.parse(
                            obj.has("status") && !obj.get("status").isJsonNull() ? obj.get("status").getAsString() : null
                        );
                        Instant updated = Instant.now();
                        if (obj.has("lastUpdated") && !obj.get("lastUpdated").isJsonNull()) {
                            try {
                                updated = Instant.parse(obj.get("lastUpdated").getAsString());
                            } catch (RuntimeException e) {
                                SculkLink.LOGGER.debug("Invalid lastUpdated timestamp in presence push: {}", e.getMessage());
                            }
                        }
                        if (profileId != null) {
                            PresenceStatusDto dto = new PresenceStatusDto(profileId, pmid, status, updated);
                            for (Consumer<PresenceStatusDto> listener : presenceListeners) {
                                listener.accept(dto);
                            }
                        }
                    }
                }
                case METHOD_FRIENDS_UPDATED -> {
                    JsonObject obj = unwrapParamsObject(params);
                    if (obj != null) {
                        UUID profileId = FriendsApiClient.parseUuid(obj.get("profileId"));
                        String name = obj.has("name") && !obj.get("name").isJsonNull() ? obj.get("name").getAsString() : "Unknown";
                        FriendUpdateType updateType = FriendUpdateType.valueOf(obj.get("updateType").getAsString().toUpperCase());
                        if (profileId != null) {
                            FriendUpdate update = new FriendUpdate(new FriendDto(profileId, name), updateType);
                            for (Consumer<FriendUpdate> listener : friendListeners) {
                                listener.accept(update);
                            }
                        }
                    }
                }
                case METHOD_RECEIVE_MESSAGE -> {
                    JsonObject first = unwrapParamsObject(params);
                    if (id != null && !id.isJsonNull()) {
                        sendResult(ws, id, new JsonObject());
                    }
                    if (first != null && first.has("From") && first.has("Message")) {
                        UUID fromPmid = FriendsApiClient.parseUuid(first.get("From"));
                        String innerJson = first.get("Message").getAsString();
                        JsonElement inner = JsonParser.parseString(innerJson);
                        if (fromPmid != null && inner.isJsonObject()) {
                            JsonObject innerObj = inner.getAsJsonObject();
                            if (innerObj.has("type")) {
                                P2pSignalMessage signal = P2pSignalMessage.fromJson(innerObj);
                                for (BiConsumer<UUID, P2pSignalMessage> listener : peerSignalListeners) {
                                    listener.accept(fromPmid, signal);
                                }
                            } else {
                                SculkLink.LOGGER.warn("Signaling service envelope from {}: {}", fromPmid, innerJson);
                            }
                        }
                    }
                    return;
                }
                default -> SculkLink.LOGGER.debug("Ignoring unknown signaling method: {}", method);
            }

            if (id != null && !id.isJsonNull()) {
                sendResult(ws, id, new JsonObject());
            }
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to process signaling message", e);
        }
    }

    private static JsonObject unwrapParamsObject(JsonElement params) {
        if (params == null || params.isJsonNull()) {
            return null;
        }
        if (params.isJsonObject()) {
            return params.getAsJsonObject();
        }
        if (params.isJsonArray() && !params.getAsJsonArray().isEmpty() && params.getAsJsonArray().get(0).isJsonObject()) {
            return params.getAsJsonArray().get(0).getAsJsonObject();
        }
        return null;
    }

    private static Duration parsePingDuration(String raw) {
        try {
            if (raw.startsWith("PT") || raw.startsWith("P")) {
                return Duration.parse(raw);
            }
            String[] parts = raw.split(":");
            if (parts.length == 3) {
                long h = Long.parseLong(parts[0]);
                long m = Long.parseLong(parts[1]);
                long s = (long) Double.parseDouble(parts[2]);
                return Duration.ofSeconds(Math.max(5, h * 3600 + m * 60 + s));
            }
            return Duration.ofSeconds(Math.max(5, Long.parseLong(raw)));
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Invalid signaling pingFrequency '{}', defaulting to 50s", raw);
            return Duration.ofSeconds(50);
        }
    }

    @Override
    public void close() {
        closed = true;
        serverlessRelay.close();
        cancelPing();
        reconnectBackoff.cancel();
        WebSocket ws = webSocket;
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "Closing");
            } catch (RuntimeException e) {
                SculkLink.LOGGER.debug("Error closing Mojang signaling WebSocket: {}", e.getMessage());
            }
            webSocket = null;
        }
        executor.shutdownNow();
    }

    private record CachedTurn(RTCIceServer iceServer, Instant expiresAt) {
    }

    private final class WsListener implements WebSocket.Listener {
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
                executor.execute(() -> handleIncomingJson(ws, full));
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            SculkLink.LOGGER.info("Mojang signaling disconnected ({}): {}", statusCode, reason);
            webSocket = null;
            cancelPing();
            scheduleReconnect();
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            SculkLink.LOGGER.warn("Mojang signaling error: {}", error.getMessage());
            webSocket = null;
            cancelPing();
            scheduleReconnect();
        }
    }
}
