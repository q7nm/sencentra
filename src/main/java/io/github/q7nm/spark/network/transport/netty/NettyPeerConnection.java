package io.github.q7nm.spark.network.transport.netty;

import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.network.metrics.TokenBucket;
import io.github.q7nm.spark.network.transport.PeerConnection;
import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.protocol.Packet;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.DefaultThreadFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

public final class NettyPeerConnection implements PeerConnection {
    private static final String WORKER_BOUNDARY = "sparkWorkerBoundary";
    private static final String READ_TIMEOUT = "sparkReadTimeout";
    private final SocketChannel channel;
    private final FrameCodec codec;
    private final boolean outbound;
    private final Consumer<Throwable> errorHandler;
    private final DefaultEventExecutor worker;
    private final Object sendLock = new Object();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicBoolean notified = new AtomicBoolean();
    private final TokenBucket inboundFrames = new TokenBucket(
            NetworkLimits.FRAME_BURST, NetworkLimits.FRAMES_PER_SECOND);
    private final TokenBucket inboundBytes = new TokenBucket(
            NetworkLimits.INPUT_BYTE_BURST, NetworkLimits.INPUT_BYTES_PER_SECOND);
    private final TokenBucket authenticatedInboundBytes = new TokenBucket(
            NetworkLimits.AUTH_INPUT_BYTE_BURST, NetworkLimits.AUTH_INPUT_BYTES_PER_SECOND);
    private volatile boolean authenticated;
    private volatile Consumer<Packet> packetHandler;
    private volatile Consumer<PeerConnection> closeHandler = connection -> {};

    public NettyPeerConnection(SocketChannel channel, FrameCodec codec,
            Consumer<Packet> packetHandler, Consumer<Throwable> errorHandler, boolean outbound) {
        this.channel = Objects.requireNonNull(channel);
        this.codec = Objects.requireNonNull(codec);
        this.packetHandler = Objects.requireNonNull(packetHandler);
        this.errorHandler = Objects.requireNonNull(errorHandler);
        this.outbound = outbound;
        if (!channel.isRegistered() || !channel.isActive() || channel.config().isAutoRead())
            throw new IllegalArgumentException("Expected active channel with manual reads");
        worker = new DefaultEventExecutor(new DefaultThreadFactory("spark-netty-peer", true));
        try {
            var allocator = new FixedRecvByteBufAllocator(64 * 1024);
            allocator.maxMessagesPerRead(1);
            channel.config().setRecvByteBufAllocator(allocator);
            var pipeline = channel.pipeline();
            pipeline.addLast("sparkWriteTimeout",
                    new WriteTimeoutHandler(NetworkLimits.WRITE_DEADLINE_MILLIS, TimeUnit.MILLISECONDS));
            pipeline.addLast("sparkLength", new LengthFieldPrepender(FrameCodec.HEADER_SIZE));
            pipeline.addLast(worker, WORKER_BOUNDARY, new ChannelInboundHandlerAdapter() {
                @Override
                public void handlerRemoved(ChannelHandlerContext ctx) {
                    try {
                        notifyClosed();
                    } finally {
                        worker.shutdownGracefully(0, 5, TimeUnit.SECONDS);
                    }
                }
            });
            pipeline.addLast(worker, READ_TIMEOUT, new ReadTimeoutHandler(
                    NetworkLimits.HANDSHAKE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
            pipeline.addLast(worker, "sparkFrames",
                    new NettyFrameDecoder(codec, this::admitInboundFrame, NetworkLimits.FRAME_DEADLINE_MILLIS));
            pipeline.addLast(worker, "sparkPackets", new PacketHandler());
        } catch (RuntimeException failure) {
            channel.close();
            if (channel.pipeline().context(WORKER_BOUNDARY) == null)
                worker.shutdownGracefully(0, 5, TimeUnit.SECONDS);
            throw failure;
        }
    }

    io.netty.util.concurrent.Future<?> terminationFuture() {
        return worker.terminationFuture();
    }

    @Override public boolean isOutbound() { return outbound; }
    @Override public InetAddress remoteIpAddress() { return remoteAddress().getAddress(); }
    @Override public InetSocketAddress remoteAddress() { return channel.remoteAddress(); }
    @Override public void enableKeepAlive() { channel.config().setKeepAlive(true); }

    @Override
    public void setReadTimeoutMillis(int timeoutMillis) {
        if (timeoutMillis < 0) throw new IllegalArgumentException("Invalid read timeout");
        Runnable update = () -> {
            if (isOpen() && channel.pipeline().context(READ_TIMEOUT) != null)
                channel.pipeline().replace(READ_TIMEOUT, READ_TIMEOUT,
                        new ReadTimeoutHandler(timeoutMillis, TimeUnit.MILLISECONDS));
        };
        if (worker.inEventLoop()) update.run();
        else worker.execute(update);
    }

    @Override public void setPacketHandler(Consumer<Packet> handler) {
        packetHandler = Objects.requireNonNull(handler);
    }

    @Override public void setCloseHandler(Consumer<PeerConnection> handler) {
        closeHandler = handler == null ? connection -> {} : handler;
    }

    @Override public void markAuthenticated() { authenticated = true; }

    private boolean admitInboundFrame(int length) {
        return inboundFrames.tryConsume(1)
                && (authenticated ? authenticatedInboundBytes : inboundBytes).tryConsume(length);
    }

    @Override
    public void start() {
        if (!isOpen()) throw new IllegalStateException("Connection is closed");
        if (!started.compareAndSet(false, true)) throw new IllegalStateException("Connection already started");
        worker.execute(() -> {
            if (isOpen()) channel.read();
        });
    }

    @Override public int send(Packet packet) throws IOException {
        return send(packet, length -> true);
    }

    @Override
    public int send(Packet packet, IntPredicate admitFrame) throws IOException {
        if (channel.eventLoop().inEventLoop())
            throw new IOException("Synchronous send on network event loop");
        synchronized (sendLock) {
            if (!isOpen()) throw new IOException("Connection is closed");
            byte[] data = codec.encodePayload(packet);
            int length = data.length + FrameCodec.HEADER_SIZE;
            if (!admitFrame.test(length)) return 0;
            var boundary = channel.pipeline().context(WORKER_BOUNDARY);
            if (boundary == null || !isOpen()) throw new IOException("Connection is closed");
            var write = boundary.writeAndFlush(Unpooled.wrappedBuffer(data), channel.newPromise());
            try {
                if (!write.await(NetworkLimits.WRITE_DEADLINE_MILLIS, TimeUnit.MILLISECONDS))
                    throw new SocketTimeoutException("Frame write deadline exceeded");
                if (!write.isSuccess()) throw new IOException("Frame write failed", write.cause());
                codec.recordSent(data.length);
                return length;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                close();
                throw new IOException("Frame write interrupted", interrupted);
            } catch (IOException failure) {
                close();
                throw failure;
            }
        }
    }

    @Override public boolean isOpen() { return !closing.get() && channel.isActive(); }
    @Override public boolean isClosed() { return closing.get() || !channel.isOpen(); }

    @Override
    public void close() {
        if (closing.compareAndSet(false, true)) {
            var boundary = channel.pipeline().context(WORKER_BOUNDARY);
            if (boundary != null) boundary.close();
            else channel.close();
        }
    }

    private void notifyClosed() {
        closing.set(true);
        if (notified.compareAndSet(false, true)) closeHandler.accept(this);
    }

    private final class PacketHandler extends SimpleChannelInboundHandler<byte[]> {
        private boolean delivered;

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, byte[] payload) throws Exception {
            delivered = true;
            if (started.get() && !closing.get()) packetHandler.accept(codec.decodePayload(payload));
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            if (delivered) {
                delivered = false;
                if (started.get() && isOpen()) ctx.read();
            }
            ctx.fireChannelReadComplete();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable failure) {
            try {
                if (!closing.get()) errorHandler.accept(failure);
            } finally {
                close();
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            try {
                notifyClosed();
            } finally {
                ctx.fireChannelInactive();
            }
        }
    }
}
