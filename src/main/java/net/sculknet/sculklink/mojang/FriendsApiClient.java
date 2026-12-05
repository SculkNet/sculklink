package net.sculknet.sculklink.mojang;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.FriendModels.ActionResult;
import net.sculknet.sculklink.mojang.FriendModels.FriendData;
import net.sculknet.sculklink.mojang.FriendModels.FriendDto;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatus;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatusDto;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public final class FriendsApiClient {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient httpClient;
    private final DiscoveryClient discovery;
    private final Supplier<String> tokenSupplier;

    private volatile String friendsEtag;
    private volatile FriendData friendsCache = FriendData.empty();
    private volatile String presenceEtag;
    private volatile List<PresenceStatusDto> presenceCache = List.of();
    private volatile Instant cooldownUntil = Instant.EPOCH;

    public FriendsApiClient(HttpClient httpClient, DiscoveryClient discovery, Supplier<String> tokenSupplier) {
        this.httpClient = httpClient;
        this.discovery = discovery;
        this.tokenSupplier = tokenSupplier;
    }

    public Optional<FriendData> fetchFriends() {
        String token = tokenSupplier.get();
        if (!isValidToken(token) || Instant.now().isBefore(cooldownUntil)) {
            return Optional.empty();
        }
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(discovery.getEndpoints().getFriends()))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .GET();
            String etag = friendsEtag;
            if (etag != null) {
                builder.header("If-None-Match", etag);
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 304 && etag != null) {
                return Optional.of(friendsCache);
            }
            if (response.statusCode() == 429) {
                cooldownUntil = Instant.now().plusSeconds(15);
                SculkLink.LOGGER.warn("Mojang friends API rate-limited (429)");
                return Optional.empty();
            }
            if (response.statusCode() != 200) {
                SculkLink.LOGGER.warn("Mojang friends API returned HTTP {}", response.statusCode());
                return Optional.empty();
            }
            JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
            friendsCache = new FriendData(
                parseFriendList(body.getAsJsonArray("friends")),
                parseFriendList(body.getAsJsonArray("incomingRequests")),
                parseFriendList(body.getAsJsonArray("outgoingRequests"))
            );
            // Keep the tag only for a list that was read in full.
            friendsEtag = response.headers().firstValue("ETag").orElse(null);
            return Optional.of(friendsCache);
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to fetch Mojang friends list", e);
            return Optional.empty();
        }
    }

    void forgetFriendsTag() {
        friendsEtag = null;
    }

    public List<PresenceStatusDto> updatePresence(PresenceStatus status) {
        return updatePresence(status, false);
    }

    public List<PresenceStatusDto> updatePresence(PresenceStatus status, boolean force) {
        String token = tokenSupplier.get();
        if (!isValidToken(token) || (!force && Instant.now().isBefore(cooldownUntil))) {
            return presenceCache;
        }
        try {
            JsonObject payload = new JsonObject();
            payload.addProperty("status", status.name());
            if (status == PresenceStatus.PLAYING_HOSTED_SERVER) {
                JsonObject joinInfo = new JsonObject();
                joinInfo.add("invites", new JsonArray());
                payload.add("joinInfo", joinInfo);
            }

            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(discovery.getEndpoints().updatePresence()))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()));
            if (!force && presenceEtag != null) {
                builder.header("If-None-Match", presenceEtag);
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (force) {
                SculkLink.LOGGER.info("Mojang presence POST status={} -> HTTP {}", status.name(), response.statusCode());
            }
            if (response.statusCode() == 304) {
                return presenceCache;
            }
            if (response.statusCode() == 429) {
                cooldownUntil = Instant.now().plusSeconds(15);
                return presenceCache;
            }
            if (response.statusCode() != 200) {
                SculkLink.LOGGER.warn("Mojang presence API returned HTTP {}", response.statusCode());
                return presenceCache;
            }
            response.headers().firstValue("ETag").ifPresent(etag -> presenceEtag = etag);
            JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
            presenceCache = parsePresenceList(body.getAsJsonArray("presence"));
            return presenceCache;
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to update Mojang presence", e);
            return presenceCache;
        }
    }

    public ActionResult sendFriendRequestByName(String username) {
        JsonObject payload = new JsonObject();
        payload.addProperty("name", username);
        payload.addProperty("updateType", "ADD");
        return putFriendAction(payload);
    }

    public ActionResult acceptFriendRequest(UUID profileId) {
        return putFriendActionById(profileId, "ADD");
    }

    public ActionResult removeOrDeclineFriend(UUID profileId) {
        return putFriendActionById(profileId, "REMOVE");
    }

    public Boolean fetchFriendsEnabled() {
        String token = tokenSupplier.get();
        if (!isValidToken(token)) {
            return null;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(discovery.getEndpoints().getAttributes()))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .GET()
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                SculkLink.LOGGER.warn("Mojang attributes API returned HTTP {}", response.statusCode());
                return null;
            }
            JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonObject prefs = body.getAsJsonObject("friendsPreferences");
            if (prefs == null || !prefs.has("friends") || prefs.get("friends").isJsonNull()) {
                return false;
            }
            return "ENABLED".equalsIgnoreCase(prefs.get("friends").getAsString());
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to fetch Mojang player attributes", e);
            return null;
        }
    }

    public ActionResult updateFriendSettings(boolean friendsEnabled, boolean acceptInvites) {
        String token = tokenSupplier.get();
        if (!isValidToken(token)) {
            return ActionResult.UNAUTHORIZED;
        }
        try {
            JsonObject friendsPrefs = new JsonObject();
            friendsPrefs.addProperty("friends", friendsEnabled ? "ENABLED" : "DISABLED");
            friendsPrefs.addProperty("acceptInvites", acceptInvites ? "ENABLED" : "DISABLED");
            JsonObject payload = new JsonObject();
            payload.add("friendsPreferences", friendsPrefs);

            HttpRequest request = HttpRequest.newBuilder(URI.create(discovery.getEndpoints().updateAttributes()))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int code = response.statusCode();
            if (code >= 200 && code < 300) {
                friendsEtag = null;
                presenceEtag = null;
                return ActionResult.SUCCESS;
            }
            if (code == 401 || code == 403) {
                return ActionResult.UNAUTHORIZED;
            }
            if (code == 429) {
                cooldownUntil = Instant.now().plusSeconds(15);
                return ActionResult.RATE_LIMITED;
            }
            SculkLink.LOGGER.warn("Update friend settings returned HTTP {}: {}", code, response.body());
            return ActionResult.NETWORK_ERROR;
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to update Mojang friend settings", e);
            return ActionResult.NETWORK_ERROR;
        }
    }

    private ActionResult putFriendActionById(UUID profileId, String updateType) {
        JsonObject payload = new JsonObject();
        payload.addProperty("profileId", profileId.toString());
        payload.addProperty("updateType", updateType);
        return putFriendAction(payload);
    }

    private ActionResult putFriendAction(JsonObject payload) {
        String token = tokenSupplier.get();
        if (!isValidToken(token)) {
            return ActionResult.UNAUTHORIZED;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(discovery.getEndpoints().updateFriends()))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int code = response.statusCode();
            if (code >= 200 && code < 300) {
                friendsEtag = null;
                return ActionResult.SUCCESS;
            }
            if (code == 401 || code == 403) {
                return ActionResult.UNAUTHORIZED;
            }
            if (code == 429) {
                cooldownUntil = Instant.now().plusSeconds(15);
                return ActionResult.RATE_LIMITED;
            }
            String body = response.body() == null ? "" : response.body();
            if (body.contains("CANNOT_ADD_SELF")) {
                return ActionResult.CANNOT_ADD_SELF;
            }
            if (body.contains("UNKNOWN_PROFILE") || code == 404) {
                return ActionResult.UNKNOWN_PROFILE;
            }
            SculkLink.LOGGER.warn("Friend action returned HTTP {}: {}", code, body);
            return ActionResult.NETWORK_ERROR;
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to execute Mojang friend action", e);
            return ActionResult.NETWORK_ERROR;
        }
    }

    public static boolean isValidToken(String token) {
        return token != null && !token.isBlank() && !"0".equals(token);
    }

    private static List<FriendDto> parseFriendList(JsonArray array) {
        if (array == null) {
            return List.of();
        }
        List<FriendDto> result = new ArrayList<>(array.size());
        for (JsonElement element : array) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject obj = element.getAsJsonObject();
            UUID id = parseUuid(obj.get("profileId"));
            String name = obj.has("name") && !obj.get("name").isJsonNull() ? obj.get("name").getAsString() : "Unknown";
            if (id != null) {
                result.add(new FriendDto(id, name));
            }
        }
        return List.copyOf(result);
    }

    private static List<PresenceStatusDto> parsePresenceList(JsonArray array) {
        if (array == null) {
            return List.of();
        }
        List<PresenceStatusDto> result = new ArrayList<>(array.size());
        for (JsonElement element : array) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject obj = element.getAsJsonObject();
            UUID profileId = parseUuid(obj.get("profileId"));
            UUID pmid = parseUuid(obj.get("pmid"));
            PresenceStatus status = PresenceStatus.parse(
                obj.has("status") && !obj.get("status").isJsonNull() ? obj.get("status").getAsString() : null
            );
            Instant updated = Instant.now();
            if (obj.has("lastUpdated") && !obj.get("lastUpdated").isJsonNull()) {
                try {
                    updated = Instant.parse(obj.get("lastUpdated").getAsString());
                } catch (RuntimeException e) {
                    SculkLink.LOGGER.debug("Invalid lastUpdated timestamp in presence response: {}", e.getMessage());
                }
            }
            if (profileId != null) {
                result.add(new PresenceStatusDto(profileId, pmid, status, updated));
            }
        }
        return List.copyOf(result);
    }

    public static UUID parseUuid(JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return null;
        }
        try {
            if (element.isJsonArray()) {
                JsonArray arr = element.getAsJsonArray();
                if (arr.size() == 4) {
                    long most = ((long) arr.get(0).getAsInt() << 32) | (arr.get(1).getAsInt() & 0xFFFFFFFFL);
                    long least = ((long) arr.get(2).getAsInt() << 32) | (arr.get(3).getAsInt() & 0xFFFFFFFFL);
                    return new UUID(most, least);
                }
                return null;
            }
            String raw = element.getAsString().trim();
            if (raw.length() == 32 && !raw.contains("-")) {
                raw = raw.substring(0, 8) + "-" + raw.substring(8, 12) + "-" + raw.substring(12, 16)
                    + "-" + raw.substring(16, 20) + "-" + raw.substring(20);
            }
            return UUID.fromString(raw);
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Failed to parse UUID element '{}': {}", element, e.getMessage());
            return null;
        }
    }
}
