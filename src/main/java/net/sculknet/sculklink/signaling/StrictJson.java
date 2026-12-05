package net.sculknet.sculklink.signaling;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** For untrusted input. The caller must limit the input size first. */
final class StrictJson {
    private static final int MAX_DEPTH = 2;
    private static final int MAX_ARRAY_LENGTH = 16;

    private StrictJson() {
    }

    static Map<String, Object> parseObject(String text) {
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.setLenient(false);
            Map<String, Object> result = readObject(reader, 1);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("Data after the JSON object");
            }
            return result;
        } catch (IOException | IllegalStateException e) {
            throw new IllegalArgumentException("Invalid JSON", e);
        }
    }

    private static Map<String, Object> readObject(JsonReader reader, int depth) throws IOException {
        Map<String, Object> object = new LinkedHashMap<>();
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if (object.put(name, readValue(reader, depth)) != null) {
                throw new IllegalArgumentException("Duplicate JSON name");
            }
        }
        reader.endObject();
        return object;
    }

    private static Object readValue(JsonReader reader, int depth) throws IOException {
        JsonToken token = reader.peek();
        if (token == JsonToken.STRING) {
            return reader.nextString();
        }
        if (token == JsonToken.NUMBER) {
            return Long.parseLong(reader.nextString());
        }
        if (token == JsonToken.BEGIN_OBJECT && depth < MAX_DEPTH) {
            return readObject(reader, depth + 1);
        }
        if (token == JsonToken.BEGIN_ARRAY) {
            List<Long> values = new ArrayList<>();
            reader.beginArray();
            while (reader.hasNext()) {
                if (reader.peek() != JsonToken.NUMBER || values.size() >= MAX_ARRAY_LENGTH) {
                    throw new IllegalArgumentException("Unsupported JSON array");
                }
                values.add(Long.parseLong(reader.nextString()));
            }
            reader.endArray();
            return values;
        }
        throw new IllegalArgumentException("Unsupported JSON value");
    }
}
