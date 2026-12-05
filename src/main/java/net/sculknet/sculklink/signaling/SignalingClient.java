package net.sculknet.sculklink.signaling;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.onvoid.webrtc.RTCIceServer;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.DiscoveryClient;
import net.sculknet.sculklink.mojang.FriendModels.FriendDto;
import net.sculknet.sculklink.mojang.FriendModels.FriendUpdate;
import net.sculknet.sculklink.mojang.FriendModels.FriendUpdateType;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatus;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatusDto;
import net.sculknet.sculklink.mojang.FriendsApiClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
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
    private static final String METHOD_RECEIVE_MESSAGE = "Signaling_ReceiveMessage_v1_0";

    private static final long INITIAL_RECONNECT_MS = 2_000L;
    private static final long MAX_RECONNECT_MS = 60_000L;
    private static final Duration TURN_CACHE = Duration.ofMinutes(50);
    private static final int MAX_TURN_URLS = 8;
    private static final int MAX_TURN_SERVERS = 4;
    private static final int MAX_FRAME_BYTES = 64 * 1024;

    private final HttpClient httpClient;
    private final DiscoveryClient discovery;
    private final Supplier<String> tokenSupplier;
    private final Supplier<UUID> localProfileIdSupplier;
    private final ProfileIdentity identity;
    private final RelayClient relay;
    private final String sessionId = UUID.randomUUID().toString();
    private final String requestId = UUID.randomUUID().toString();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SculkLink-Signaling");
        t.setDaemon(true);
        return t;
    });

    private final List<Consumer<PresenceStatusDto>> presenceListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<FriendUpdate>> friendListeners = new CopyOnWriteArrayList<>();
    private final List<BiConsumer<UUID, PeerMessage>> peerSignalListeners = new CopyOnWriteArrayList<>();

    private final ReconnectBackoff reconnectBackoff = new ReconnectBackoff(executor, INITIAL_RECONNECT_MS, MAX_RECONNECT_MS);

    private volatile boolean closed;
    private volatile boolean authRejected;
    private volatile WebSocket webSocket;
    private volatile Duration pingInterval = Duration.ofSeconds(50);
    private volatile CachedTurn cachedTurn;
    private final Object turnLock = new Object();
    // Guarded by turnLock. Callers for the same profile share one request.
    private CompletableFuture<List<RTCIceServer>> turnRequest;
    private UUID turnRequestProfile;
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
        this.identity = new ProfileIdentity(localProfileIdSupplier);
        this.relay = new RelayClient(
            httpClient,
            relayUrlSupplier,
            localProfileIdSupplier,
            identity,
            (fromProfileId, message) -> {
                for (BiConsumer<UUID, PeerMessage> listener : peerSignalListeners) {
                    try {
                        listener.accept(fromProfileId, message);
                    } catch (RuntimeException e) {
                        SculkLink.LOGGER.warn("Failed to process a peer message", e);
                    }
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

    public void addPeerSignalListener(BiConsumer<UUID, PeerMessage> listener) {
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
        return relay.acquire(lease);
    }

    public void releaseRelay(String lease) {
        relay.release(lease);
    }

    public CompletableFuture<Void> sendClientMessage(UUID targetProfileId, PeerMessage message) {
        return relay.send(List.of(targetProfileId), message);
    }

    public CompletableFuture<Void> sendClientMessage(Collection<UUID> targetProfileIds, PeerMessage message) {
        return relay.send(targetProfileIds, message);
    }

    public ProfileIdentity identity() {
        return identity;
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

    public CompletableFuture<List<RTCIceServer>> requestTurnAuth() {
        CachedTurn cached = cachedTurn;
        UUID profileId = localProfileIdSupplier.get();
        if (cached != null && cached.profileId().equals(profileId) && Instant.now().isBefore(cached.expiresAt())) {
            return CompletableFuture.completedFuture(cached.iceServers());
        }
        synchronized (turnLock) {
            if (turnRequest == null || turnRequest.isDone() || !Objects.equals(turnRequestProfile, profileId)) {
                turnRequestProfile = profileId;
                turnRequest = fetchTurnAuth(profileId);
            }
            return turnRequest.copy();
        }
    }

    public CompletableFuture<List<RTCIceServer>> requestOptionalTurnAuth() {
        return requestTurnAuth().handle((turnServers, err) -> {
            if (err != null) {
                SculkLink.LOGGER.warn("TURN credentials unavailable ({}), proceeding with STUN only", err.getMessage());
                return List.of();
            }
            return turnServers;
        });
    }

    private CompletableFuture<List<RTCIceServer>> fetchTurnAuth(UUID profileId) {
        return relay.turnServers().thenApply(servers -> {
            List<RTCIceServer> turnServers = new ArrayList<>();
            for (JsonElement element : servers) {
                if (turnServers.size() == MAX_TURN_SERVERS) break;
                RTCIceServer ice = parseTurnServer(element);
                if (ice != null) turnServers.add(ice);
            }
            if (turnServers.isEmpty()) {
                throw new IllegalStateException("TURN credential response has no TURN servers");
            }
            List<RTCIceServer> result = List.copyOf(turnServers);
            cachedTurn = new CachedTurn(profileId, result, Instant.now().plus(TURN_CACHE));
            return result;
        });
    }

    private static RTCIceServer parseTurnServer(JsonElement element) {
        if (!element.isJsonObject()) return null;
        JsonObject server = element.getAsJsonObject();
        String username = nonEmptyString(server.get("username"));
        String credential = nonEmptyString(server.get("credential"));
        JsonElement urls = server.get("urls");
        if (username == null || credential == null || urls == null) return null;
        RTCIceServer ice = new RTCIceServer();
        ice.username = username;
        ice.password = credential;
        for (JsonElement url : urls.isJsonArray() ? urls.getAsJsonArray() : singleton(urls)) {
            String value = nonEmptyString(url);
            if (value != null && ice.urls.size() < MAX_TURN_URLS
                && (value.startsWith("turn:") || value.startsWith("turns:"))) {
                ice.urls.add(value);
            }
        }
        return ice.urls.isEmpty() ? null : ice;
    }

    private static String nonEmptyString(JsonElement element) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) return null;
        String value = element.getAsString();
        return value.isEmpty() ? null : value;
    }

    private static JsonArray singleton(JsonElement element) {
        JsonArray array = new JsonArray();
        array.add(element);
        return array;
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

            if (!msg.has("method") && msg.has("error") && msg.get("error").isJsonObject()) {
                SculkLink.LOGGER.debug("Mojang signaling returned a JSON-RPC error");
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
                // Peer messages use only the SculkLink relay. Acknowledge and ignore this one.
                case METHOD_RECEIVE_MESSAGE -> {
                }
                default -> SculkLink.LOGGER.debug("Ignoring unknown signaling method: {}", method);
            }

            if (id != null && !id.isJsonNull()) {
                sendResult(ws, id, new JsonObject());
            }
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to process a Mojang signaling message: {}", e.getClass().getSimpleName());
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
        relay.close();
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

    private record CachedTurn(UUID profileId, List<RTCIceServer> iceServers, Instant expiresAt) {
    }

    private final class WsListener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();
        private boolean oversized;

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
                String full = buffer.toString();
                if (!oversized && full.getBytes(StandardCharsets.UTF_8).length <= MAX_FRAME_BYTES) {
                    executor.execute(() -> handleIncomingJson(ws, full));
                } else {
                    SculkLink.LOGGER.debug("Dropped an oversized Mojang signaling message");
                }
                buffer.setLength(0);
                oversized = false;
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
