package io.github.q7nm.sencentra.protocol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

public final class JsonDecoding {
    private JsonDecoding() {
    }

    public static <T> T tree(ObjectMapper mapper, JsonNode node, Class<? extends T> type)
            throws JsonProcessingException {
        T decoded = mapper.treeToValue(node, type);
        if (decoded == null)
            throw new IllegalArgumentException("Null JSON payload");
        return decoded;
    }

    public static <T> T read(ObjectMapper mapper, byte[] bytes, Class<? extends T> type)
            throws IOException {
        T decoded = mapper.readValue(bytes, type);
        if (decoded == null)
            throw new IOException("Null JSON value");
        return decoded;
    }
}
