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

    private static final int HEADER_SIZE = 4;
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

        if (packet == null) {
            throw new IllegalArgumentException("Packet must not be null");
        }

        byte[] data = objectMapper.writeValueAsBytes(packet);

        if (data.length == 0 || data.length > MAX_FRAME_SIZE) {
            throw new IOException("Invalid frame size");
        }

        if (!admitFrame.test(data.length + HEADER_SIZE)) return 0;

        synchronized (output) {
            DataOutputStream out = new DataOutputStream(output);

            out.writeInt(data.length);
            out.write(data);
            out.flush();
            statistics.frameSent(data.length + HEADER_SIZE);
        }
        return data.length + HEADER_SIZE;
    }

    public Packet read(java.net.Socket socket,java.util.function.IntPredicate admitFrame,long timeoutMillis) throws IOException {
        if(timeoutMillis<=0 || timeoutMillis>60_000) throw new IllegalArgumentException("Invalid frame deadline");
        int idleTimeout=socket.getSoTimeout();
        InputStream input=socket.getInputStream();
        try {
            return read(new InputStream() {
                private long deadline;
                private boolean started;

                private void beforeRead() throws IOException {
                    if(!started) return;
                    long remaining=deadline-System.nanoTime();
                    if(remaining<=0) throw new java.net.SocketTimeoutException("Frame deadline exceeded");
                    int millis=(int)Math.max(1,java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining));
                    socket.setSoTimeout(idleTimeout==0?millis:Math.min(idleTimeout,millis));
                }

                private void afterRead(int count) throws IOException {
                    if(count<=0) return;
                    if(!started) {
                        started=true;
                        deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
                    } else if(deadline-System.nanoTime()<=0) {
                        throw new java.net.SocketTimeoutException("Frame deadline exceeded");
                    }
                }

                @Override public int read() throws IOException {
                    beforeRead();
                    int value=input.read();
                    afterRead(value<0?0:1);
                    return value;
                }

                @Override public int read(byte[] bytes,int offset,int length) throws IOException {
                    beforeRead();
                    int count=input.read(bytes,offset,length);
                    afterRead(count);
                    return count;
                }
            },admitFrame);
        } finally {
            if(!socket.isClosed()) socket.setSoTimeout(idleTimeout);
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

        if (frameLength <= 0 || frameLength > MAX_FRAME_SIZE) {
            statistics.rejectFrame();
            throw new IOException("Invalid frame size: " + frameLength);
        }

        if (!admitFrame.test(frameLength + HEADER_SIZE)) {
            statistics.rejectFrame();
            throw new IOException("Inbound frame rate limit exceeded");
        }

        byte[] data = new byte[frameLength];

        in.readFully(data);

        statistics.frameReceived(frameLength + HEADER_SIZE);
        try {
            Object decoded = objectMapper.<Packet>readValue(data, Packet.class);
            if (!(decoded instanceof Packet packet)) throw new IOException("Null packet");
            return packet;
        } catch (IOException | RuntimeException exception) {
            statistics.invalidPacket();
            throw exception;
        }
    }
}
