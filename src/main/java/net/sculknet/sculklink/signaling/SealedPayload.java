package net.sculknet.sculklink.signaling;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public sealed interface SealedPayload {
    int MAX_SDP_CHARS = 6000;
    int MAX_UDP_PORTS = 4;

    record JoinAccepted(List<Integer> udpPorts) implements SealedPayload {
        public JoinAccepted {
            udpPorts = List.copyOf(udpPorts);
        }

        @Override
        public String encode() {
            JsonObject json = new JsonObject();
            json.addProperty("type", "JOIN_ACCEPTED");
            JsonArray ports = new JsonArray();
            udpPorts.forEach(ports::add);
            json.add("udpPorts", ports);
            return json.toString();
        }
    }

    record Offer(String sdp) implements SealedPayload {
        @Override
        public String encode() {
            return sdpJson("OFFER", sdp);
        }
    }

    record Answer(String sdp) implements SealedPayload {
        @Override
        public String encode() {
            return sdpJson("ANSWER", sdp);
        }
    }

    record Close() implements SealedPayload {
        @Override
        public String encode() {
            JsonObject json = new JsonObject();
            json.addProperty("type", "CLOSE");
            return json.toString();
        }
    }

    String encode();

    static boolean isUdpPort(long port) {
        return port >= 1024 && port <= 65535;
    }

    private static String sdpJson(String type, String sdp) {
        if (sdp == null || sdp.isEmpty() || sdp.length() > MAX_SDP_CHARS) {
            throw new IllegalArgumentException("Invalid session description length");
        }
        JsonObject json = new JsonObject();
        json.addProperty("type", type);
        json.addProperty("sdp", sdp);
        return json.toString();
    }

    static SealedPayload decode(String text) {
        if (text.getBytes(StandardCharsets.UTF_8).length > PeerMessage.MAX_BODY_BYTES) {
            throw new IllegalArgumentException("Payload too long");
        }
        Map<String, Object> json = StrictJson.parseObject(text);
        String type = WireFields.string(json, "type");
        switch (type) {
            case "JOIN_ACCEPTED" -> {
                WireFields.requireNames(json, "type", "udpPorts");
                if (!(json.get("udpPorts") instanceof List<?> values) || values.size() > MAX_UDP_PORTS) {
                    throw new IllegalArgumentException("Invalid UDP port list");
                }
                List<Integer> ports = new ArrayList<>();
                for (Object value : values) {
                    if (!(value instanceof Long port)) {
                        throw new IllegalArgumentException("Invalid UDP port");
                    }
                    if (!isUdpPort(port) || ports.contains(port.intValue())) {
                        throw new IllegalArgumentException("Invalid UDP port");
                    }
                    ports.add(port.intValue());
                }
                return new JoinAccepted(ports);
            }
            case "OFFER", "ANSWER" -> {
                WireFields.requireNames(json, "type", "sdp");
                String sdp = WireFields.string(json, "sdp");
                if (sdp.isEmpty() || sdp.length() > MAX_SDP_CHARS) {
                    throw new IllegalArgumentException("Invalid session description length");
                }
                return type.equals("OFFER") ? new Offer(sdp) : new Answer(sdp);
            }
            case "CLOSE" -> {
                WireFields.requireNames(json, "type");
                return new Close();
            }
            default -> throw new IllegalArgumentException("Unknown payload type");
        }
    }
}
