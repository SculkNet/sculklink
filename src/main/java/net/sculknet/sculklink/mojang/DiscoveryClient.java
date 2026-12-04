package net.sculknet.sculklink.mojang;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.sculknet.sculklink.SculkLink;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public final class DiscoveryClient {
    public static final String DISCOVERY_URL = "https://discovery.minecraftservices.com/minecraft/client";

    public static final Endpoints FALLBACK = new Endpoints(
        "https://api.minecraftservices.com/friends",
        "https://api.minecraftservices.com/friends",
        "https://api.minecraftservices.com/presence",
        "https://api.minecraftservices.com/player/attributes",
        "https://api.minecraftservices.com/player/attributes",
        "https://signaling-afd.franchise.minecraft-services.net/api/v1.0/configuration/java",
        "{signalingUri}/ws/v1.0/messaging/connect/java"
    );

    private final HttpClient httpClient;
    private volatile Endpoints cached;

    public DiscoveryClient(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public Endpoints getEndpoints() {
        Endpoints existing = cached;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cached != null) {
                return cached;
            }
            cached = fetch();
            return cached;
        }
    }

    private Endpoints fetch() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(DISCOVERY_URL))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                SculkLink.LOGGER.warn("Mojang discovery returned HTTP {}, using fallback endpoints", response.statusCode());
                return FALLBACK;
            }
            JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonObject discovery = root.getAsJsonObject("discovery");
            if (discovery == null) {
                return FALLBACK;
            }
            String getFriends = readUri(discovery, "player", "getFriends", FALLBACK.getFriends());
            String updateFriends = readUri(discovery, "player", "updateFriends", FALLBACK.updateFriends());
            String updatePresence = readUri(discovery, "player", "updatePresence", FALLBACK.updatePresence());
            String getAttributes = readUri(discovery, "player", "getAttributes", FALLBACK.getAttributes());
            String updateAttributes = readUri(discovery, "player", "updateAttributes", FALLBACK.updateAttributes());
            String signalingConfig = readUri(discovery, "signaling", "getConfiguration", FALLBACK.signalingConfiguration());
            String signalingConnect = readUri(discovery, "signaling", "connect", FALLBACK.signalingConnectTemplate());
            return new Endpoints(getFriends, updateFriends, updatePresence, getAttributes, updateAttributes, signalingConfig, signalingConnect);
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Failed to fetch Mojang discovery document, using fallback endpoints", e);
            return FALLBACK;
        }
    }

    private static String readUri(JsonObject discovery, String service, String endpoint, String fallback) {
        try {
            JsonObject serviceObj = discovery.getAsJsonObject(service);
            if (serviceObj == null) {
                return fallback;
            }
            JsonObject endpoints = serviceObj.getAsJsonObject("endpoints");
            if (endpoints == null) {
                return fallback;
            }
            JsonObject entry = endpoints.getAsJsonObject(endpoint);
            if (entry == null || !entry.has("uri")) {
                return fallback;
            }
            String uri = entry.get("uri").getAsString();
            if (uri == null || uri.isBlank()) {
                return fallback;
            }
            if (uri.startsWith("{signalingUri}/")) {
                return uri;
            }
            if (!isTrustedMojangUri(uri)) {
                SculkLink.LOGGER.warn("Ignoring untrusted discovery URI for {}/{}: {}", service, endpoint, uri);
                return fallback;
            }
            return uri;
        } catch (RuntimeException e) {
            SculkLink.LOGGER.debug("Malformed discovery entry for {}/{}: {}", service, endpoint, e.getMessage());
            return fallback;
        }
    }

    public static boolean isTrustedMojangUri(String rawUri) {
        try {
            URI parsed = URI.create(rawUri);
            String scheme = parsed.getScheme();
            String host = parsed.getHost();
            if (scheme == null || host == null) {
                return false;
            }
            boolean secureScheme = "https".equalsIgnoreCase(scheme) || "wss".equalsIgnoreCase(scheme);
            String lowerHost = host.toLowerCase();
            boolean trustedHost = lowerHost.equals("api.minecraftservices.com")
                || lowerHost.endsWith(".minecraftservices.com")
                || lowerHost.endsWith(".minecraft-services.net");
            return secureScheme && trustedHost;
        } catch (IllegalArgumentException e) {
            SculkLink.LOGGER.debug("Invalid URI in discovery document '{}': {}", rawUri, e.getMessage());
            return false;
        }
    }

    public record Endpoints(
        String getFriends,
        String updateFriends,
        String updatePresence,
        String getAttributes,
        String updateAttributes,
        String signalingConfiguration,
        String signalingConnectTemplate
    ) {
    }
}
