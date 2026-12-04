package io.github.q7nm.sencentra.protocol;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;

import java.io.IOException;
import java.util.Objects;
import java.util.function.IntPredicate;

public class FrameCodec {

    public static final int HEADER_SIZE = 4;
    private static final int MAX_FRAME_SIZE = NetworkLimits.MAX_FRAME_BYTES;

    private final ObjectMapper objectMapper;

    private final NetworkStatistics statistics;

    public FrameCodec(NetworkStatistics statistics) {
        this.statistics = Objects.requireNonNull(statistics);
        this.objectMapper = new ObjectMapper();
        objectMapper.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        objectMapper.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.objectMapper.getFactory().setStreamReadConstraints(
                StreamReadConstraints.builder()
                        .maxNestingDepth(32)
                        .maxStringLength(MAX_FRAME_SIZE)
                        .maxNumberLength(64)
                        .build());
    }

    public void recordSent(int payloadLength) {
        statistics.frameSent(payloadLength + HEADER_SIZE);
    }

    public byte[] encodePayload(Packet packet) throws IOException {
        if (packet == null) {
            throw new IllegalArgumentException("Packet must not be null");
        }

        byte[] data = objectMapper.writeValueAsBytes(packet);

        if (data.length == 0 || data.length > MAX_FRAME_SIZE) {
            throw new IOException("Invalid frame size");
        }
        return data;
    }

    public void admitInboundLength(int frameLength, IntPredicate admitFrame)
            throws IOException {
        if (frameLength <= 0 || frameLength > MAX_FRAME_SIZE) {
            statistics.rejectFrame();
            throw new IOException("Invalid frame size: " + frameLength);
        }
        if (!admitFrame.test(frameLength + HEADER_SIZE)) {
            statistics.rejectFrame();
            throw new IOException("Inbound frame rate limit exceeded");
        }
    }

    public Packet decodePayload(byte[] data) throws IOException {
        statistics.frameReceived(data.length + HEADER_SIZE);
        try {
            return JsonDecoding.read(objectMapper, data, Packet.class);
        } catch (IOException | RuntimeException exception) {
            statistics.invalidPacket();
            throw exception;
        }
    }

}
