package net.sculknet.sculklink.signaling;

import com.google.gson.JsonObject;
import net.sculknet.sculklink.signaling.ProfileIdentity.Certificate;

import java.nio.charset.StandardCharsets;
import java.util.Map;

public sealed interface PeerMessage {
    int VERSION = 2;
    int MAX_BODY_BYTES = 10 * 1024;
    int X25519_KEY_BYTES = 44;
    int NONCE_BYTES = 16;
    int IV_BYTES = 12;
    int MAX_PUBLIC_KEY_BYTES = 800;
    int MAX_SIGNATURE_BYTES = 1024;

    record HostQuery(String qid) implements PeerMessage {
        @Override
        public String encode() {
            JsonObject json = Codec.start("HOST_QUERY");
            json.addProperty("qid", qid);
            return json.toString();
        }
    }

    /** A null {@code qid} makes this an announcement. */
    record HostOnline(String qid) implements PeerMessage {
        @Override
        public String encode() {
            JsonObject json = Codec.start("HOST_ONLINE");
            if (qid != null) {
                json.addProperty("qid", qid);
            }
            return json.toString();
        }
    }

    record HostOffline() implements PeerMessage {
        @Override
        public String encode() {
            return Codec.start("HOST_OFFLINE").toString();
        }
    }

    record JoinRequest(String sid, byte[] eph, byte[] nonce) implements PeerMessage {
        @Override
        public String encode() {
            JsonObject json = Codec.start("JOIN_REQUEST");
            json.addProperty("sid", sid);
            json.addProperty("eph", WireFields.encode(eph));
            json.addProperty("nonce", WireFields.encode(nonce));
            return json.toString();
        }
    }

    record JoinChallenge(String sid, byte[] eph, byte[] nonce, Certificate cert, byte[] sig) implements PeerMessage {
        @Override
        public String encode() {
            JsonObject json = Codec.start("JOIN_CHALLENGE");
            json.addProperty("sid", sid);
            json.addProperty("eph", WireFields.encode(eph));
            json.addProperty("nonce", WireFields.encode(nonce));
            json.add("cert", Codec.certificate(cert));
            json.addProperty("sig", WireFields.encode(sig));
            return json.toString();
        }
    }

    record JoinProof(String sid, Certificate cert, byte[] sig) implements PeerMessage {
        @Override
        public String encode() {
            JsonObject json = Codec.start("JOIN_PROOF");
            json.addProperty("sid", sid);
            json.add("cert", Codec.certificate(cert));
            json.addProperty("sig", WireFields.encode(sig));
            return json.toString();
        }
    }

    record Sealed(String sid, long seq, byte[] iv, byte[] ct) implements PeerMessage {
        @Override
        public String encode() {
            JsonObject json = Codec.start("SEALED");
            json.addProperty("sid", sid);
            json.addProperty("seq", seq);
            json.addProperty("iv", WireFields.encode(iv));
            json.addProperty("ct", WireFields.encode(ct));
            return json.toString();
        }
    }

    String encode();

    static PeerMessage decode(String body) {
        if (body == null || body.length() > MAX_BODY_BYTES
            || body.getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException("Message too long");
        }
        Map<String, Object> json = StrictJson.parseObject(body);
        if (WireFields.number(json, "v") != VERSION) {
            throw new IllegalArgumentException("Unsupported message version");
        }
        switch (WireFields.string(json, "type")) {
            case "HOST_QUERY" -> {
                WireFields.requireNames(json, "v", "type", "qid");
                return new HostQuery(WireFields.id(json, "qid"));
            }
            case "HOST_ONLINE" -> {
                if (!json.containsKey("qid")) {
                    WireFields.requireNames(json, "v", "type");
                    return new HostOnline(null);
                }
                WireFields.requireNames(json, "v", "type", "qid");
                return new HostOnline(WireFields.id(json, "qid"));
            }
            case "HOST_OFFLINE" -> {
                WireFields.requireNames(json, "v", "type");
                return new HostOffline();
            }
            case "JOIN_REQUEST" -> {
                WireFields.requireNames(json, "v", "type", "sid", "eph", "nonce");
                return new JoinRequest(
                    WireFields.id(json, "sid"),
                    WireFields.bytes(json, "eph", X25519_KEY_BYTES, X25519_KEY_BYTES),
                    WireFields.bytes(json, "nonce", NONCE_BYTES, NONCE_BYTES));
            }
            case "JOIN_CHALLENGE" -> {
                WireFields.requireNames(json, "v", "type", "sid", "eph", "nonce", "cert", "sig");
                return new JoinChallenge(
                    WireFields.id(json, "sid"),
                    WireFields.bytes(json, "eph", X25519_KEY_BYTES, X25519_KEY_BYTES),
                    WireFields.bytes(json, "nonce", NONCE_BYTES, NONCE_BYTES),
                    Codec.certificate(WireFields.object(json, "cert")),
                    WireFields.bytes(json, "sig", 1, MAX_SIGNATURE_BYTES));
            }
            case "JOIN_PROOF" -> {
                WireFields.requireNames(json, "v", "type", "sid", "cert", "sig");
                return new JoinProof(
                    WireFields.id(json, "sid"),
                    Codec.certificate(WireFields.object(json, "cert")),
                    WireFields.bytes(json, "sig", 1, MAX_SIGNATURE_BYTES));
            }
            case "SEALED" -> {
                WireFields.requireNames(json, "v", "type", "sid", "seq", "iv", "ct");
                long seq = WireFields.number(json, "seq");
                if (seq < 1) {
                    throw new IllegalArgumentException("Invalid sequence number");
                }
                return new Sealed(
                    WireFields.id(json, "sid"),
                    seq,
                    WireFields.bytes(json, "iv", IV_BYTES, IV_BYTES),
                    WireFields.bytes(json, "ct", 16, MAX_BODY_BYTES));
            }
            default -> throw new IllegalArgumentException("Unknown message type");
        }
    }

    final class Codec {
        private Codec() {
        }

        private static JsonObject start(String type) {
            JsonObject json = new JsonObject();
            json.addProperty("v", VERSION);
            json.addProperty("type", type);
            return json;
        }

        private static JsonObject certificate(Certificate certificate) {
            JsonObject json = new JsonObject();
            json.addProperty("expiresAt", certificate.expiresAt());
            json.addProperty("publicKey", WireFields.encode(certificate.publicKey()));
            json.addProperty("keySignature", WireFields.encode(certificate.keySignature()));
            return json;
        }

        private static Certificate certificate(Map<?, ?> json) {
            WireFields.requireNames(json, "expiresAt", "publicKey", "keySignature");
            return new Certificate(
                WireFields.number(json, "expiresAt"),
                WireFields.bytes(json, "publicKey", 1, MAX_PUBLIC_KEY_BYTES),
                WireFields.bytes(json, "keySignature", 1, MAX_SIGNATURE_BYTES));
        }
    }
}
