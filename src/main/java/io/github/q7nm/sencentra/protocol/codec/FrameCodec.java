package io.github.q7nm.sencentra.protocol.codec;

import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;

import java.io.IOException;
import java.util.Objects;
import java.util.function.IntPredicate;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.protocol.payload.ProfilePayload;
import io.github.q7nm.sencentra.protocol.payload.messaging.SessionMissingPayload;

public class FrameCodec {

    public static final int HEADER_SIZE = 4;
    private static final int MAX_FRAME_SIZE = NetworkLimits.MAX_FRAME_BYTES;

    private final ObjectMapper objectMapper;

    private final NetworkStatistics statistics;

    public FrameCodec(NetworkStatistics statistics) {
        this.statistics = Objects.requireNonNull(statistics);
        this.objectMapper = JsonMapper
                .builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                                .maxStringLength(MAX_FRAME_SIZE).maxNumberLength(64).build())
                        .build())
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    }

    public void recordSent(int payloadLength) {
        statistics.frameSent(payloadLength + HEADER_SIZE);
    }

    public byte[] encodePayload(Packet packet) throws IOException {
        if (packet == null) {
            throw new IllegalArgumentException("Packet must not be null");
        }

        byte[] data;
        try {
            data = objectMapper.writeValueAsBytes(packet);
        } catch (JacksonException exception) {
            throw new IOException("Invalid packet serialization", exception);
        }

        if (data.length == 0 || data.length > MAX_FRAME_SIZE) {
            throw new IOException("Invalid frame size");
        }
        validateControlFrame(packet, data.length);
        return data;
    }

    private static void validateControlFrame(Packet packet, int length) throws IOException {
        if (packet.type() == PacketType.SESSION_MISSING) {
            try {
                if (length + HEADER_SIZE > SessionMissingPayload.MAX_FRAME_BYTES)
                    throw new IOException("Session missing frame exceeds limit");
                SessionMissingPayload.requireShape(packet.payload());
            } catch (IllegalArgumentException | JacksonException exception) {
                throw new IOException("Invalid session missing frame", exception);
            }
        }

        if (!ProfilePayload.handles(packet.type()))
            return;
        try {
            if (length + HEADER_SIZE > ProfilePayload.frameBudgetBytes(packet.type(), packet.payload()))
                throw new IOException("Profile frame exceeds limit");
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid profile frame", exception);
        }
    }

    public void admitInboundLength(int frameLength, IntPredicate admitFrame) throws IOException {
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
            Packet packet = JsonDecoding.read(objectMapper, data, Packet.class);
            validateControlFrame(packet, data.length);
            return packet;
        } catch (IOException | RuntimeException exception) {
            statistics.invalidPacket();
            throw exception;
        }
    }
}
