package net.sculknet.sculklink.signaling;

import java.util.Base64;
import java.util.Map;
import java.util.Set;

final class WireFields {
    private static final int ID_BYTES = 16;

    private WireFields() {
    }

    static void requireNames(Map<?, ?> object, String... names) {
        if (!object.keySet().equals(Set.of(names))) {
            throw new IllegalArgumentException("Unexpected message fields");
        }
    }

    static String string(Map<?, ?> object, String name) {
        if (object.get(name) instanceof String value) {
            return value;
        }
        throw new IllegalArgumentException("Missing text field " + name);
    }

    static long number(Map<?, ?> object, String name) {
        if (object.get(name) instanceof Long value) {
            return value;
        }
        throw new IllegalArgumentException("Missing number field " + name);
    }

    static Map<?, ?> object(Map<?, ?> object, String name) {
        if (object.get(name) instanceof Map<?, ?> value) {
            return value;
        }
        throw new IllegalArgumentException("Missing object field " + name);
    }

    static String id(Map<?, ?> object, String name) {
        String value = string(object, name);
        if (value.length() != 22) {
            throw new IllegalArgumentException("Invalid ID " + name);
        }
        byte[] decoded = Base64.getUrlDecoder().decode(value);
        if (decoded.length != ID_BYTES || !encodeId(decoded).equals(value)) {
            throw new IllegalArgumentException("Invalid ID " + name);
        }
        return value;
    }

    static String encodeId(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static byte[] bytes(Map<?, ?> object, String name, int minLength, int maxLength) {
        String value = string(object, name);
        if (value.length() > (maxLength + 2) / 3 * 4) {
            throw new IllegalArgumentException("Field too long " + name);
        }
        byte[] decoded = Base64.getDecoder().decode(value);
        if (decoded.length < minLength || decoded.length > maxLength || !encode(decoded).equals(value)) {
            throw new IllegalArgumentException("Invalid base64 field " + name);
        }
        return decoded;
    }

    static String encode(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }
}
