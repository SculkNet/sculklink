package net.sculknet.sculklink.signaling;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.FriendsApiClient;

import javax.crypto.KeyAgreement;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class P2pSessionCrypto {
    private static final String MOJANG_JOIN_URL = "https://sessionserver.mojang.com/session/minecraft/join";
    private static final String MOJANG_HAS_JOINED_URL = "https://sessionserver.mojang.com/session/minecraft/hasJoined";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final SecureRandom RANDOM = new SecureRandom();

    private P2pSessionCrypto() {
    }

    public static KeyPair generateX25519KeyPair() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("X25519");
            return kpg.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException("X25519 key generation failed", e);
        }
    }

    public static String encodePublicKey(PublicKey key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    public static PublicKey decodePublicKey(String base64X509) {
        try {
            byte[] encoded = Base64.getDecoder().decode(base64X509);
            KeyFactory kf = KeyFactory.getInstance("X25519");
            return kf.generatePublic(new X509EncodedKeySpec(encoded));
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid X25519 public key", e);
        }
    }

    public static String generateNonceBase64() {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        return Base64.getEncoder().encodeToString(nonce);
    }

    public static String computeServerId(
        String sessionId,
        String nonceBase64,
        String hostPubKeyBase64,
        String clientPubKeyBase64,
        UUID hostProfileId,
        UUID clientProfileId
    ) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            sha1.update("sculklink-auth-v1:".getBytes(StandardCharsets.UTF_8));
            sha1.update(sessionId.getBytes(StandardCharsets.UTF_8));
            sha1.update((byte) ':');
            sha1.update(Base64.getDecoder().decode(nonceBase64));
            sha1.update((byte) ':');
            sha1.update(Base64.getDecoder().decode(hostPubKeyBase64));
            sha1.update((byte) ':');
            sha1.update(Base64.getDecoder().decode(clientPubKeyBase64));
            sha1.update((byte) ':');
            sha1.update(hostProfileId.toString().toLowerCase().getBytes(StandardCharsets.UTF_8));
            sha1.update((byte) ':');
            sha1.update(clientProfileId.toString().toLowerCase().getBytes(StandardCharsets.UTF_8));
            return new BigInteger(sha1.digest()).toString(16);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute Mojang serverId hash", e);
        }
    }

    public static byte[] deriveSessionAesKey(KeyPair localKeyPair, PublicKey remotePublicKey, String serverId) {
        try {
            KeyAgreement ka = KeyAgreement.getInstance("X25519");
            ka.init(localKeyPair.getPrivate());
            ka.doPhase(remotePublicKey, true);
            byte[] sharedSecret = ka.generateSecret();

            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            sha256.update("sculklink:session-aes:v1:".getBytes(StandardCharsets.UTF_8));
            sha256.update(sharedSecret);
            sha256.update((byte) ':');
            sha256.update(serverId.getBytes(StandardCharsets.UTF_8));
            return sha256.digest();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to derive X25519 session key", e);
        }
    }

    public static CompletableFuture<Void> submitMojangJoinProof(
        HttpClient httpClient,
        String accessToken,
        UUID clientProfileId,
        String serverId
    ) {
        if (!FriendsApiClient.isValidToken(accessToken) || clientProfileId == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("No valid Microsoft session token for P2P auth"));
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("accessToken", accessToken);
        payload.addProperty("selectedProfile", undash(clientProfileId));
        payload.addProperty("serverId", serverId);

        HttpRequest request = HttpRequest.newBuilder(URI.create(MOJANG_JOIN_URL))
            .timeout(TIMEOUT)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
            .build();

        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            .thenAccept(resp -> {
                if (resp.statusCode() != 204 && resp.statusCode() != 200) {
                    throw new IllegalStateException("Mojang session join proof failed (HTTP " + resp.statusCode() + ")");
                }
            });
    }

    public static CompletableFuture<Boolean> verifyMojangHasJoined(
        HttpClient httpClient,
        String expectedUsername,
        UUID expectedProfileId,
        String serverId
    ) {
        if (expectedUsername == null || expectedUsername.isBlank() || expectedProfileId == null || serverId == null) {
            return CompletableFuture.completedFuture(false);
        }
        String url = MOJANG_HAS_JOINED_URL
            + "?username=" + URLEncoder.encode(expectedUsername, StandardCharsets.UTF_8)
            + "&serverId=" + URLEncoder.encode(serverId, StandardCharsets.UTF_8);

        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .timeout(TIMEOUT)
            .header("Accept", "application/json")
            .GET()
            .build();

        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            .thenApply(resp -> {
                if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                    SculkLink.LOGGER.warn("Mojang hasJoined rejected P2P peer {} (HTTP {})", expectedUsername, resp.statusCode());
                    return false;
                }
                JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
                UUID verifiedId = FriendsApiClient.parseUuid(obj.get("id"));
                boolean match = expectedProfileId.equals(verifiedId);
                if (!match) {
                    SculkLink.LOGGER.warn("Mojang hasJoined UUID mismatch: expected {}, got {}", expectedProfileId, verifiedId);
                }
                return match;
            })
            .exceptionally(err -> {
                SculkLink.LOGGER.warn("Mojang hasJoined check failed for {}: {}", expectedUsername, err.getMessage());
                return false;
            });
    }

    private static String undash(UUID id) {
        return id.toString().replace("-", "");
    }
}
