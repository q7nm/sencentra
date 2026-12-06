package io.github.q7nm.sencentra.network.transport;

import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.protocol.Packet;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.function.IntPredicate;

public final class StreamFrameCodec extends FrameCodec {

    public StreamFrameCodec(NetworkStatistics statistics) {
        super(statistics);
    }

    public int write(OutputStream output, Packet packet)
            throws IOException {

        return write(output, packet, length -> true);
    }

    public int write(OutputStream output, Packet packet, IntPredicate admitFrame)
            throws IOException {

        byte[] data = encodePayload(packet);

        if (!admitFrame.test(data.length + HEADER_SIZE))
            return 0;

        synchronized (output) {
            DataOutputStream out = new DataOutputStream(output);

            out.writeInt(data.length);
            out.write(data);
            out.flush();
            recordSent(data.length);
        }
        return data.length + HEADER_SIZE;
    }

    public Packet read(InputStream input) throws IOException {
        return read(input, length -> true);
    }

    public Packet read(InputStream input, IntPredicate admitFrame)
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
