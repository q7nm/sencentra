package io.github.q7nm.sencentra.network.transport.netty;

import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.network.transport.StreamFrameCodec;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.LengthFieldPrepender;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;

public final class NettyFrameCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    private static void expectFailure(Runnable action, Class<? extends Throwable> type) {
        try {
            action.run();
        } catch (Exception exception) {
            for (Throwable cause = exception; cause != null; cause = cause.getCause())
                if (type.isInstance(cause))
                    return;
            throw new AssertionError("Unexpected frame failure", exception);
        }
        throw new AssertionError("Expected failure: " + type.getSimpleName());
    }

    private static void rejectHeader(int length, IntPredicate admission) {
        var statistics = new NetworkStatistics();
        var channel = new EmbeddedChannel(new NettyFrameDecoder(
                new FrameCodec(statistics), admission, 1000));
        try {
            expectFailure(() -> channel.writeInbound(Unpooled.buffer(4).writeInt(length)),
                    IOException.class);
            check(!channel.isOpen(), "Rejected header left channel open");
            check(channel.readInbound() == null, "Rejected header emitted data");
            check(statistics.snapshot().rejectedFrames() == 1, "Header rejection accounting");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    public static void main(String[] args) throws Exception {
        var statistics = new NetworkStatistics();
        var codec = new StreamFrameCodec(statistics);
        var packet = new Packet(PacketType.PING, "a".repeat(64), "b".repeat(64),
                "netty-check", 0, List.of(), 0, JsonDecoding.createMapper().createObjectNode());
        var stream = new ByteArrayOutputStream();
        codec.write(stream, packet);
        byte[] wire = stream.toByteArray();
        byte[] body = codec.encodePayload(packet);

        var encoder = new EmbeddedChannel(new LengthFieldPrepender(FrameCodec.HEADER_SIZE));
        try {
            check(encoder.writeOutbound(Unpooled.wrappedBuffer(body)), "No encoded frame");
            ByteBuf header = encoder.readOutbound();
            ByteBuf payload = encoder.readOutbound();
            try {
                var actual = new byte[header.readableBytes() + payload.readableBytes()];
                header.readBytes(actual, 0, FrameCodec.HEADER_SIZE);
                payload.readBytes(actual, FrameCodec.HEADER_SIZE, body.length);
                check(Arrays.equals(wire, actual), "Netty changed wire bytes");
            } finally {
                header.release();
                payload.release();
            }
        } finally {
            encoder.finishAndReleaseAll();
        }

        var admissions = new AtomicInteger();
        var channel = new EmbeddedChannel(new NettyFrameDecoder(codec, size -> {
            check(size == wire.length, "Incorrect wire size at admission");
            admissions.incrementAndGet();
            return true;
        }, 1000));
        try {
            for (int i = 0; i < wire.length - 1; i++) {
                check(!channel.writeInbound(Unpooled.wrappedBuffer(new byte[] { wire[i] })),
                        "Partial frame emitted");
                check(admissions.get() == (i >= 3 ? 1 : 0), "Admission not at header");
            }
            byte[] tail = new byte[1 + wire.length];
            tail[0] = wire[wire.length - 1];
            System.arraycopy(wire, 0, tail, 1, wire.length);
            check(channel.writeInbound(Unpooled.wrappedBuffer(tail)), "No decoded frames");
            for (int i = 0; i < 2; i++) {
                byte[] received = channel.readInbound();
                check(Arrays.equals(received, body), "Decoded payload changed");
                check(codec.decodePayload(received).equals(packet), "Decoded packet changed");
            }
            check(channel.readInbound() == null && admissions.get() == 2, "Frame boundaries");
            check(statistics.snapshot().receivedFrames() == 2
                    && statistics.snapshot().receivedBytes() == 2L * wire.length, "Received accounting");
        } finally {
            channel.finishAndReleaseAll();
        }

        rejectHeader(0, n -> {
            throw new AssertionError("Invalid length admitted");
        });
        rejectHeader(-1, n -> {
            throw new AssertionError("Negative length admitted");
        });
        rejectHeader(NetworkLimits.MAX_FRAME_BYTES + 1,
                n -> {
                    throw new AssertionError("Oversize length admitted");
                });
        rejectHeader(64, n -> false);

        var slow = new EmbeddedChannel(new NettyFrameDecoder(codec, n -> true, 1000));
        try {
            slow.freezeTime();
            slow.advanceTimeBy(2, TimeUnit.SECONDS);
            slow.runScheduledPendingTasks();
            check(slow.isOpen(), "Idle channel counted as partial frame");
            slow.writeInbound(Unpooled.buffer(1).writeByte(0));
            slow.advanceTimeBy(600, TimeUnit.MILLISECONDS);
            slow.runScheduledPendingTasks();
            slow.writeInbound(Unpooled.buffer(1).writeByte(0));
            slow.advanceTimeBy(500, TimeUnit.MILLISECONDS);
            slow.runScheduledPendingTasks();
            expectFailure(slow::checkException, SocketTimeoutException.class);
            check(!slow.isOpen(), "Slow frame left channel open");
        } finally {
            slow.finishAndReleaseAll();
        }

        var completed = new EmbeddedChannel(new NettyFrameDecoder(codec, n -> true, 1000));
        try {
            completed.freezeTime();
            check(completed.writeInbound(Unpooled.wrappedBuffer(wire)), "Complete frame missing");
            check(Arrays.equals((byte[]) completed.readInbound(), body), "Complete frame changed");
            completed.advanceTimeBy(2, TimeUnit.SECONDS);
            completed.runScheduledPendingTasks();
            completed.checkException();
            check(completed.isOpen(), "Completed frame timer not cancelled");
        } finally {
            completed.finishAndReleaseAll();
        }

        var invalid = new EmbeddedChannel(new NettyFrameDecoder(codec, n -> true, 1000));
        try {
            check(invalid.writeInbound(Unpooled.buffer(8).writeInt(4).writeBytes(new byte[] { 'n', 'u', 'l', 'l' })),
                    "Raw frame missing");
            try {
                codec.decodePayload(invalid.readInbound());
                throw new AssertionError("Null JSON accepted");
            } catch (IOException expected) {
                check(statistics.snapshot().invalidPackets() == 1, "Invalid JSON accounting");
            }
        } finally {
            invalid.finishAndReleaseAll();
        }

        System.out.println("Sencentra Netty frame encoding, admission and absolute deadline checks passed");
    }
}
