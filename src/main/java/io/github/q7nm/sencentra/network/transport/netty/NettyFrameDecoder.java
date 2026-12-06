package io.github.q7nm.sencentra.network.transport.netty;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.util.concurrent.ScheduledFuture;

import java.io.EOFException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;

final class NettyFrameDecoder extends LengthFieldBasedFrameDecoder {

    private final FrameCodec codec;
    private final IntPredicate admission;
    private final long deadlineNanos;
    private ScheduledFuture<?> timer;
    private long startedAt;
    private boolean admitted;
    private boolean failed;

    NettyFrameDecoder(FrameCodec codec, IntPredicate admission, long deadlineMillis) {
        super(NetworkLimits.MAX_FRAME_BYTES + FrameCodec.HEADER_SIZE,
                0, FrameCodec.HEADER_SIZE, 0, FrameCodec.HEADER_SIZE);
        if (deadlineMillis <= 0 || deadlineMillis > 60_000)
            throw new IllegalArgumentException("Invalid frame deadline");
        this.codec = Objects.requireNonNull(codec);
        this.admission = Objects.requireNonNull(admission);
        this.deadlineNanos = TimeUnit.MILLISECONDS.toNanos(deadlineMillis);
    }

    @Override
    protected Object decode(ChannelHandlerContext ctx, ByteBuf in) throws Exception {
        if (failed) {
            in.skipBytes(in.readableBytes());
            return null;
        }
        if (!in.isReadable())
            return null;

        if (timer == null) {
            startedAt = System.nanoTime();
            timer = ctx.executor().schedule(() -> {
                failed = true;
                cancelDeadline();
                try {
                    ctx.fireExceptionCaught(new SocketTimeoutException("Frame deadline exceeded"));
                } finally {
                    ctx.close();
                }
            }, deadlineNanos, TimeUnit.NANOSECONDS);
        }
        try {
            if (System.nanoTime() - startedAt >= deadlineNanos)
                throw new SocketTimeoutException("Frame deadline exceeded");

            if (!admitted) {
                if (in.readableBytes() < FrameCodec.HEADER_SIZE)
                    return null;
                codec.admitInboundLength(in.getInt(in.readerIndex()), admission);
                admitted = true;
            }

            ByteBuf frame = (ByteBuf) super.decode(ctx, in);
            if (frame == null)
                return null;
            try {
                byte[] payload = new byte[frame.readableBytes()];
                frame.readBytes(payload);
                return payload;
            } finally {
                frame.release();
                admitted = false;
                cancelDeadline();
            }
        } catch (Exception failure) {
            failed = true;
            cancelDeadline();
            in.skipBytes(in.readableBytes());
            ctx.close();
            throw failure;
        }
    }

    @Override
    protected void decodeLast(ChannelHandlerContext ctx, ByteBuf in, List<Object> out)
            throws Exception {
        try {
            super.decodeLast(ctx, in, out);
            if (!failed && (admitted || in.isReadable()))
                throw new EOFException("Incomplete frame");
        } finally {
            cancelDeadline();
        }
    }

    @Override
    protected void handlerRemoved0(ChannelHandlerContext ctx) throws Exception {
        cancelDeadline();
        super.handlerRemoved0(ctx);
    }

    private void cancelDeadline() {
        if (timer != null) {
            timer.cancel(false);
            timer = null;
        }
    }
}
