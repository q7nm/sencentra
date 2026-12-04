package io.github.q7nm.sencentra.protocol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;

public final class JsonDecoding {
    private JsonDecoding() {
    }

    public static <T> @NonNull T tree(ObjectMapper mapper, JsonNode node, Class<? extends T> type)
            throws JsonProcessingException {
        @Nullable
        T decoded = mapper.treeToValue(node, type);
        if (decoded == null)
            throw new IllegalArgumentException("Null JSON payload");
        return decoded;
    }

    public static <T> @NonNull T read(ObjectMapper mapper, byte[] bytes, Class<? extends T> type)
            throws IOException {
        @Nullable
        T decoded = mapper.readValue(bytes, type);
        if (decoded == null)
            throw new IOException("Null JSON value");
        return decoded;
    }
}
