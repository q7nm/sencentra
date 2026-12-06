package io.github.q7nm.sencentra.network.transport.netty;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.protocol.Packet;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.LengthFieldPrepender;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.Future;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

public final class NettyPeerConnection implements PeerConnection {

    private static final String READ_TIMEOUT = "sencentraReadTimeout";
    private final SocketChannel channel;
    private final FrameCodec codec;
    private final boolean outbound;
    private final Consumer<Throwable> errorHandler;
    private final DefaultEventExecutor worker;
    private final Object sendLock = new Object();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicBoolean notified = new AtomicBoolean();
    private boolean processing;
    private final TokenBucket inboundFrames = new TokenBucket(
            NetworkLimits.FRAME_BURST, NetworkLimits.FRAMES_PER_SECOND);
    private final TokenBucket inboundBytes = new TokenBucket(
            NetworkLimits.INPUT_BYTE_BURST, NetworkLimits.INPUT_BYTES_PER_SECOND);
    private final TokenBucket authenticatedInboundBytes = new TokenBucket(
            NetworkLimits.AUTH_INPUT_BYTE_BURST, NetworkLimits.AUTH_INPUT_BYTES_PER_SECOND);
    private volatile boolean authenticated;
    private volatile Consumer<Packet> packetHandler;
    private volatile Consumer<PeerConnection> closeHandler = connection -> {
    };

    public NettyPeerConnection(SocketChannel channel, FrameCodec codec,
            Consumer<Packet> packetHandler, Consumer<Throwable> errorHandler, boolean outbound) {
        this.channel = Objects.requireNonNull(channel);
        this.codec = Objects.requireNonNull(codec);
        this.packetHandler = Objects.requireNonNull(packetHandler);
        this.errorHandler = Objects.requireNonNull(errorHandler);
        this.outbound = outbound;
        if (!channel.isRegistered() || !channel.isActive() || channel.config().isAutoRead())
            throw new IllegalArgumentException("Expected active channel with manual reads");
        worker = new DefaultEventExecutor(new DefaultThreadFactory("sencentra-netty-peer", true));
        try {
            if (channel.eventLoop().inEventLoop())
                configurePipeline();
            else
                channel.eventLoop().submit(this::configurePipeline).syncUninterruptibly();
        } catch (RuntimeException failure) {
            channel.close();
            worker.shutdownGracefully(0, 5, TimeUnit.SECONDS);
            throw failure;
        }
    }

    private void configurePipeline() {
        if (!channel.isActive())
            throw new IllegalStateException("Connection closed during setup");
        var allocator = new FixedRecvByteBufAllocator(64 * 1024);
        allocator.maxMessagesPerRead(1);
        channel.config().setRecvByteBufAllocator(allocator);
        channel.pipeline()
                .addLast("sencentraWriteTimeout",
                        new WriteTimeoutHandler(NetworkLimits.WRITE_DEADLINE_MILLIS, TimeUnit.MILLISECONDS))
                .addLast("sencentraLength", new LengthFieldPrepender(FrameCodec.HEADER_SIZE))
                .addLast(READ_TIMEOUT, new ApplicationReadTimeout(NetworkLimits.HANDSHAKE_TIMEOUT_MILLIS))
                .addLast("sencentraFrames", new NettyFrameDecoder(codec, this::admitInboundFrame,
                        NetworkLimits.FRAME_DEADLINE_MILLIS))
                .addLast("sencentraPackets", new PacketHandler());
    }

    Future<?> terminationFuture() {
        return worker.terminationFuture();
    }

    boolean inWorkerThread() {
        return worker.inEventLoop();
    }

    @Override
    public boolean isOutbound() {
        return outbound;
    }

    @Override
    public InetAddress remoteIpAddress() {
        return remoteAddress().getAddress();
    }

    @Override
    public InetSocketAddress remoteAddress() {
        return channel.remoteAddress();
    }

    @Override
    public void enableKeepAlive() {
        channel.config().setKeepAlive(true);
    }

    @Override
    public void setReadTimeoutMillis(int timeoutMillis) {
        if (timeoutMillis < 0)
            throw new IllegalArgumentException("Invalid read timeout");
        Runnable update = () -> {
            if (isOpen() && channel.pipeline().context(READ_TIMEOUT) != null)
                channel.pipeline().replace(READ_TIMEOUT, READ_TIMEOUT,
                        new ApplicationReadTimeout(timeoutMillis));
        };
        if (channel.eventLoop().inEventLoop())
            update.run();
        else
            channel.eventLoop().execute(update);
    }

    @Override
    public void setPacketHandler(Consumer<Packet> handler) {
        packetHandler = Objects.requireNonNull(handler);
    }

    @Override
    public void setCloseHandler(Consumer<PeerConnection> handler) {
        closeHandler = handler == null ? connection -> {
        } : handler;
    }

    @Override
    public void markAuthenticated() {
        authenticated = true;
    }

    boolean admitInboundFrame(int length) {
        return inboundFrames.tryConsume(1)
                && (authenticated ? authenticatedInboundBytes : inboundBytes).tryConsume(length);
    }

    @Override
    public void start() {
        if (!isOpen())
            throw new IllegalStateException("Connection is closed");
        if (!started.compareAndSet(false, true))
            throw new IllegalStateException("Connection already started");
        channel.eventLoop().execute(() -> {
            if (isOpen())
                channel.read();
        });
    }

    @Override
    public int send(Packet packet) throws IOException {
        return send(packet, length -> true);
    }

    @Override
    public int send(Packet packet, IntPredicate admitFrame) throws IOException {
        if (channel.eventLoop().inEventLoop())
            throw new IOException("Synchronous send on network event loop");
        synchronized (sendLock) {
            if (!isOpen())
                throw new IOException("Connection is closed");
            byte[] data = codec.encodePayload(packet);
            int length = data.length + FrameCodec.HEADER_SIZE;
            if (!admitFrame.test(length))
                return 0;
            if (!isOpen())
                throw new IOException("Connection is closed");
            var write = channel.writeAndFlush(Unpooled.wrappedBuffer(data), channel.newPromise());
            try {
                if (!write.await(NetworkLimits.WRITE_DEADLINE_MILLIS, TimeUnit.MILLISECONDS))
                    throw new SocketTimeoutException("Frame write deadline exceeded");
                if (!write.isSuccess())
                    throw new IOException("Frame write failed", write.cause());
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

    @Override
    public boolean isOpen() {
        return !closing.get() && channel.isActive();
    }

    @Override
    public boolean isClosed() {
        return closing.get() || !channel.isOpen();
    }

    @Override
    public void close() {
        if (closing.compareAndSet(false, true))
            channel.close();
    }

    private void notifyClosed() {
        if (notified.compareAndSet(false, true)) {
            worker.execute(() -> {
                closing.set(true);
                try {
                    closeHandler.accept(this);
                } finally {
                    worker.shutdownGracefully(0, 5, TimeUnit.SECONDS);
                }
            });
        }
    }

    private final class ApplicationReadTimeout extends ReadTimeoutHandler {

        ApplicationReadTimeout(int timeoutMillis) {
            super(timeoutMillis, TimeUnit.MILLISECONDS);
        }

        @Override
        protected void readTimedOut(ChannelHandlerContext ctx) throws Exception {
            if (processing)
                resetReadTimeout();
            else
                super.readTimedOut(ctx);
        }
    }

    private final class PacketHandler extends SimpleChannelInboundHandler<byte[]> {

        private List<byte[]> batch = new ArrayList<>();

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, byte[] payload) {
            if (started.get() && !closing.get())
                batch.add(payload);
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            if (!batch.isEmpty()) {
                List<byte[]> received = batch;
                batch = new ArrayList<>();
                processing = true;
                worker.execute(() -> process(received));
            }
            ctx.fireChannelReadComplete();
        }

        private void process(List<byte[]> received) {
            try {
                for (byte[] payload : received) {
                    if (closing.get())
                        break;
                    packetHandler.accept(codec.decodePayload(payload));
                }
            } catch (Throwable failure) {
                try {
                    if (!closing.get())
                        errorHandler.accept(failure);
                } finally {
                    close();
                }
            } finally {
                if (isOpen())
                    channel.eventLoop().execute(() -> {
                        processing = false;
                        if (isOpen()) {
                            var timeout = (ReadTimeoutHandler) channel.pipeline().get(READ_TIMEOUT);
                            if (timeout != null)
                                timeout.resetReadTimeout();
                            channel.read();
                        }
                    });
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable failure) {
            if (!closing.get() && !notified.get()) {
                worker.execute(() -> errorHandler.accept(failure));
            }
            close();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            notifyClosed();
            ctx.fireChannelInactive();
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            notifyClosed();
        }
    }
}
