package net.sculknet.sculklink.signaling;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

public record P2pSignalMessage(
    Type type,
    String sessionId,
    String sdp,
    String candidate,
    String sdpMid,
    int sdpMLineIndex,
    String publicKey,
    String nonce,
    List<Integer> udpPorts
) {
    public enum Type {
        HOST_ONLINE,
        HOST_OFFLINE,
        HOST_QUERY,
        JOIN_REQUEST,
        JOIN_CHALLENGE,
        JOIN_PROOF,
        JOIN_ACCEPTED,
        JOIN_REJECTED,
        INVITE_DECLINED,
        OFFER,
        ANSWER,
        ICE_CANDIDATE
    }

    public static P2pSignalMessage hostOnline() {
        return new P2pSignalMessage(Type.HOST_ONLINE, "host", null, null, null, 0, null, null, List.of());
    }

    public static P2pSignalMessage hostOffline() {
        return new P2pSignalMessage(Type.HOST_OFFLINE, "host", null, null, null, 0, null, null, List.of());
    }

    public static P2pSignalMessage hostQuery() {
        return new P2pSignalMessage(Type.HOST_QUERY, "host", null, null, null, 0, null, null, List.of());
    }

    public static P2pSignalMessage joinRequest(String sessionId, String clientPublicKey) {
        return new P2pSignalMessage(Type.JOIN_REQUEST, sessionId, null, null, null, 0, clientPublicKey, null, List.of());
    }

    public static P2pSignalMessage joinChallenge(String sessionId, String nonce, String hostPublicKey) {
        return new P2pSignalMessage(Type.JOIN_CHALLENGE, sessionId, null, null, null, 0, hostPublicKey, nonce, List.of());
    }

    public static P2pSignalMessage joinProof(String sessionId) {
        return new P2pSignalMessage(Type.JOIN_PROOF, sessionId, null, null, null, 0, null, null, List.of());
    }

    public static P2pSignalMessage joinAccepted(String sessionId, List<Integer> udpPorts) {
        return new P2pSignalMessage(Type.JOIN_ACCEPTED, sessionId, null, null, null, 0, null, null, udpPorts != null ? List.copyOf(udpPorts) : List.of());
    }

    public static P2pSignalMessage joinRejected(String sessionId) {
        return new P2pSignalMessage(Type.JOIN_REJECTED, sessionId, null, null, null, 0, null, null, List.of());
    }

    public static P2pSignalMessage offer(String sessionId, String sdp) {
        return new P2pSignalMessage(Type.OFFER, sessionId, sdp, null, null, 0, null, null, List.of());
    }

    public static P2pSignalMessage answer(String sessionId, String sdp) {
        return new P2pSignalMessage(Type.ANSWER, sessionId, sdp, null, null, 0, null, null, List.of());
    }

    public static P2pSignalMessage iceCandidate(String sessionId, String candidate, String sdpMid, int sdpMLineIndex) {
        return new P2pSignalMessage(Type.ICE_CANDIDATE, sessionId, null, candidate, sdpMid, sdpMLineIndex, null, null, List.of());
    }

    public boolean requiresSessionKey() {
        return type == Type.OFFER || type == Type.ANSWER || type == Type.ICE_CANDIDATE;
    }

    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", type.name());
        obj.addProperty("sessionId", sessionId);
        if (sdp != null) {
            obj.addProperty("sdp", sdp);
        }
        if (publicKey != null) {
            obj.addProperty("publicKey", publicKey);
        }
        if (nonce != null) {
            obj.addProperty("nonce", nonce);
        }
        if (udpPorts != null && !udpPorts.isEmpty()) {
            JsonArray arr = new JsonArray();
            for (Integer port : udpPorts) {
                if (port != null) {
                    arr.add(port);
                }
            }
            obj.add("udpPorts", arr);
        }
        if (candidate != null) {
            JsonObject ice = new JsonObject();
            ice.addProperty("candidate", candidate);
            if (sdpMid != null) {
                ice.addProperty("sdpMid", sdpMid);
            }
            ice.addProperty("sdpMLineIndex", sdpMLineIndex);
            obj.add("iceCandidate", ice);
        }
        return obj;
    }

    public static P2pSignalMessage fromJson(JsonObject obj) {
        Type type = Type.valueOf(obj.get("type").getAsString());
        String sessionId = str(obj, "sessionId");
        String sdp = str(obj, "sdp");
        String publicKey = str(obj, "publicKey");
        String nonce = str(obj, "nonce");
        String candidate = null;
        String sdpMid = "0";
        int sdpMLineIndex = 0;
        if (obj.has("iceCandidate") && obj.get("iceCandidate").isJsonObject()) {
            JsonObject ice = obj.getAsJsonObject("iceCandidate");
            candidate = str(ice, "candidate");
            String mid = str(ice, "sdpMid");
            if (mid != null) {
                sdpMid = mid;
            }
            if (ice.has("sdpMLineIndex")) {
                sdpMLineIndex = ice.get("sdpMLineIndex").getAsInt();
            }
        } else if (type == Type.ICE_CANDIDATE && sdp != null) {
            candidate = sdp;
        }
        List<Integer> udpPorts = List.of();
        if (obj.has("udpPorts") && obj.get("udpPorts").isJsonArray()) {
            List<Integer> parsed = new ArrayList<>();
            for (JsonElement el : obj.getAsJsonArray("udpPorts")) {
                if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
                    parsed.add(el.getAsInt());
                }
            }
            udpPorts = List.copyOf(parsed);
        }
        return new P2pSignalMessage(type, sessionId, sdp, candidate, sdpMid, sdpMLineIndex, publicKey, nonce, udpPorts);
    }

    private static String str(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }
}
