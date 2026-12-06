package io.github.q7nm.sencentra.protocol;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;

public final class JsonDecoding {

    private JsonDecoding() {
    }

    public static ObjectMapper createMapper() {
        return JsonMapper.builder(JsonFactory.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build())
                .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
    }

    public static <T> @NonNull T tree(ObjectMapper mapper, JsonNode node, Class<? extends T> type)
            throws IOException {
        @Nullable
        T decoded;
        try {
            decoded = mapper.treeToValue(node, type);
        } catch (JacksonException exception) {
            throw new IOException("Invalid JSON payload", exception);
        }
        if (decoded == null)
            throw new IllegalArgumentException("Null JSON payload");
        return decoded;
    }

    public static <T> @NonNull T read(ObjectMapper mapper, byte[] bytes, Class<? extends T> type)
            throws IOException {
        @Nullable
        T decoded;
        try {
            decoded = mapper.readValue(bytes, type);
        } catch (JacksonException exception) {
            throw new IOException("Invalid JSON value", exception);
        }
        if (decoded == null)
            throw new IOException("Null JSON value");
        return decoded;
    }
}
