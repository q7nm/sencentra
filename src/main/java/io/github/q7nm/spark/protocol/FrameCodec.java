package io.github.q7nm.spark.protocol;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.StreamReadConstraints;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.network.metrics.NetworkStatistics;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import java.nio.ByteBuffer;

public class FrameCodec {

    public static final int HEADER_SIZE = 4;
    private static final int MAX_FRAME_SIZE = NetworkLimits.MAX_FRAME_BYTES;

    private final ObjectMapper objectMapper;

    private final NetworkStatistics statistics;

    public FrameCodec(NetworkStatistics statistics) {
        this.statistics = java.util.Objects.requireNonNull(statistics);
        this.objectMapper = new ObjectMapper();
        objectMapper.enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        objectMapper.enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.objectMapper.getFactory().setStreamReadConstraints(
                StreamReadConstraints.builder()
                        .maxNestingDepth(32)
                        .maxStringLength(MAX_FRAME_SIZE)
                        .maxNumberLength(64)
                        .build());
    }

    public int write(OutputStream output, Packet packet)
            throws IOException {

        return write(output, packet, length -> true);
    }

    public int write(OutputStream output, Packet packet, java.util.function.IntPredicate admitFrame)
            throws IOException {

        byte[] data = encodePayload(packet);

        if (!admitFrame.test(data.length + HEADER_SIZE)) return 0;

        synchronized (output) {
            DataOutputStream out = new DataOutputStream(output);

            out.writeInt(data.length);
            out.write(data);
            out.flush();
            recordSent(data.length);
        }
        return data.length + HEADER_SIZE;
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

    public void admitInboundLength(int frameLength, java.util.function.IntPredicate admitFrame)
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

    public Packet read(InputStream input) throws IOException {
        return read(input, length -> true);
    }

    public Packet read(InputStream input, java.util.function.IntPredicate admitFrame)
            throws IOException {

        DataInputStream in = new DataInputStream(input);

        int firstByte = in.read();

        if (firstByte == -1) {
            return null;
        }

        byte[] header = new byte[HEADER_SIZE];
        header[0] = (byte) firstByte;

        in.readFully(header, 1, HEADER_SIZE - 1);

        int frameLength = ByteBuffer.wrap(header).getInt();

        admitInboundLength(frameLength, admitFrame);

        byte[] data = new byte[frameLength];

        in.readFully(data);
        return decodePayload(data);
    }
}
