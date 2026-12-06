package io.github.q7nm.sencentra.network.transport.netty;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.network.discovery.NetworkAddresses;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.network.transport.TransportDialer;
import io.github.q7nm.sencentra.network.transport.TransportListener;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.protocol.Packet;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.Future;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class NettyTransport implements TransportListener, TransportDialer {

    private final int port;
    private final InetAddress bindAddress;
    private final FrameCodec codec;
    private final Consumer<Packet> packetHandler;
    private final Consumer<Throwable> errorHandler;
    private final Consumer<PeerConnection> connectionHandler;
    private final int connectTimeout;
    private final Predicate<InetSocketAddress> endpointAllowed;
    private final MultiThreadIoEventLoopGroup io;
    private final DefaultChannelGroup channels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE, true);
    private final Semaphore slots = new Semaphore(NetworkLimits.MAX_CONNECTIONS);
    private final Set<NettyPeerConnection> peers = ConcurrentHashMap.newKeySet();
    private final ExecutorService preparation = Executors.newVirtualThreadPerTaskExecutor();
    private final ThreadLocal<Boolean> preparing = new ThreadLocal<>();

    private volatile Channel listener;
    private volatile boolean closed;
    private final ShutdownWait.Once shutdown = new ShutdownWait.Once();
    private int activeDials;

    public NettyTransport(int port, InetAddress bindAddress, FrameCodec codec,
            Consumer<Packet> packetHandler, Consumer<Throwable> errorHandler,
            Consumer<PeerConnection> connectionHandler, int connectTimeout,
            Predicate<InetSocketAddress> endpointAllowed) {
        if (port < 0 || port > 65535 || connectTimeout <= 0)
            throw new IllegalArgumentException("Invalid transport options");
        this.port = port;
        this.bindAddress = bindAddress;
        this.codec = Objects.requireNonNull(codec);
        this.packetHandler = Objects.requireNonNull(packetHandler);
        this.errorHandler = Objects.requireNonNull(errorHandler);
        this.connectionHandler = Objects.requireNonNull(connectionHandler);
        this.connectTimeout = connectTimeout;
        this.endpointAllowed = Objects.requireNonNull(endpointAllowed);
        io = new MultiThreadIoEventLoopGroup(2, new DefaultThreadFactory("sencentra-netty-io", true),
                NioIoHandler.newFactory());
    }

    @Override
    public synchronized void start() throws IOException {
        if (closed || listener != null)
            throw new IllegalStateException("Transport already started or closed");
        var bind = new ServerBootstrap().group(io)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.AUTO_READ, false)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        channels.add(channel);
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(ChannelHandlerContext ctx) {
                                accept(channel);
                                ctx.fireChannelActive();
                            }
                        });
                    }
                }).bind(new InetSocketAddress(bindAddress, port));
        try {
            await(bind, connectTimeout);
            listener = bind.channel();
            channels.add(listener);
        } catch (IOException | RuntimeException failure) {
            bind.channel().close();
            throw failure;
        }
    }

    private void accept(SocketChannel channel) {
        if (closed || !slots.tryAcquire()) {
            channel.close();
            return;
        }
        try {
            preparation.execute(() -> {
                preparing.set(true);
                try {
                    prepare(channel, false, connectionHandler);
                } catch (IOException | RuntimeException failure) {
                    if (!closed)
                        errorHandler.accept(failure);
                } finally {
                    preparing.remove();
                }
            });
        } catch (RejectedExecutionException failure) {
            slots.release();
            channel.close();
            if (!closed)
                errorHandler.accept(failure);
        }
    }

    private NettyPeerConnection prepare(SocketChannel channel, boolean outbound,
            Consumer<PeerConnection> handler) throws IOException {
        NettyPeerConnection connection = null;
        try {
            if (closed || !channel.isActive())
                throw new IOException("Transport or connection closed");
            connection = new NettyPeerConnection(channel, codec, packetHandler, errorHandler, outbound);
            NettyPeerConnection tracked = connection;
            peers.add(tracked);
            if (closed || !tracked.isOpen())
                throw new IOException("Transport or connection closed");
            handler.accept(tracked);
            tracked.start();
            if (closed)
                throw new IOException("Transport closed");
            return tracked;
        } catch (IOException | RuntimeException failure) {
            if (connection != null)
                connection.close();
            else {
                channel.close();
                slots.release();
            }
            throw failure;
        } finally {
            if (connection != null) {
                NettyPeerConnection tracked = connection;
                tracked.terminationFuture().addListener(done -> {
                    peers.remove(tracked);
                    slots.release();
                });
            }
        }
    }

    @Override
    public PeerConnection connect(String host, int port) throws IOException {
        return connect(host, port, connectionHandler, connectTimeout);
    }

    @Override
    public PeerConnection connect(String host, int port, Consumer<PeerConnection> handler,
            int timeout) throws IOException {
        if (host == null || host.isBlank() || port < 1 || port > 65535 || handler == null || timeout <= 0)
            throw new IllegalArgumentException("Invalid connection options");
        for (var loop : io) {
            if (loop.inEventLoop())
                throw new IOException("Synchronous connect on network event loop");
        }
        synchronized (this) {
            if (closed)
                throw new IOException("Transport closed");
            activeDials++;
        }
        boolean nested = Boolean.TRUE.equals(preparing.get());
        preparing.set(true);
        try {
            return dial(host, port, handler, timeout);
        } finally {
            if (!nested)
                preparing.remove();
            synchronized (this) {
                activeDials--;
                notifyAll();
            }
        }
    }

    private PeerConnection dial(String host, int port, Consumer<PeerConnection> handler,
            int timeout) throws IOException {
        var addresses = NetworkAddresses.resolve(host).stream()
                .filter(address -> endpointAllowed.test(new InetSocketAddress(address, port))).toList();
        if (addresses.isEmpty())
            throw new IOException("No permitted endpoint: " + host + ":" + port);
        if (!slots.tryAcquire())
            throw new IOException("Connection limit reached");
        boolean handedOff = false;
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
            IOException failure = new IOException("No reachable address: " + host);
            for (int i = 0; i < addresses.size() && !closed; i++) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0)
                    break;
                int attempt = (int) Math.max(1, remaining / (addresses.size() - i));
                var connect = new Bootstrap().group(io).channel(NioSocketChannel.class)
                        .option(ChannelOption.AUTO_READ, false)
                        .option(ChannelOption.TCP_NODELAY, true)
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, attempt)
                        .handler(new ChannelInitializer<SocketChannel>() {
                            @Override
                            protected void initChannel(SocketChannel channel) {
                                channels.add(channel);
                            }
                        }).connect(new InetSocketAddress(addresses.get(i), port));
                try {
                    await(connect, attempt);
                } catch (IOException exception) {
                    connect.channel().close();
                    if (Thread.currentThread().isInterrupted())
                        throw exception;
                    failure = exception;
                    continue;
                }
                handedOff = true;
                return prepare((SocketChannel) connect.channel(), true, handler);
            }
            if (closed)
                throw new IOException("Transport closed");
            throw failure;
        } finally {
            if (!handedOff)
                slots.release();
        }
    }

    private static void await(ChannelFuture future, int timeout) throws IOException {
        try {
            if (!future.await(timeout, TimeUnit.MILLISECONDS))
                throw new SocketTimeoutException("Network operation timed out");
            if (!future.isSuccess())
                throw new IOException("Network operation failed", future.cause());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Network operation interrupted", interrupted);
        }
    }

    @Override
    public boolean isRunning() {
        Channel current = listener;
        return !closed && current != null && current.isActive();
    }

    @Override
    public int getPort() {
        Channel current = listener;
        return current != null && current.localAddress() instanceof InetSocketAddress address
                ? address.getPort()
                : -1;
    }

    private synchronized boolean awaitDials(long millis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (activeDials != 0) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0)
                return false;
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return true;
    }

    public void requireExternalShutdownThread() {
        if (Boolean.TRUE.equals(preparing.get()))
            throw new IllegalStateException("Connection preparation cannot close its own transport");
        for (var loop : io) {
            if (loop.inEventLoop())
                throw new IllegalStateException("Network event loop cannot close its own transport");
        }
        for (var peer : peers) {
            if (peer.inWorkerThread())
                throw new IllegalStateException("Peer worker cannot close its own transport");
        }
    }

    @Override
    public void close() {
        requireExternalShutdownThread();
        shutdown.run(this::closeResources);
    }

    private void closeResources() {
        synchronized (this) {
            closed = true;
        }
        ShutdownWait.stopAll(this::closeConnections, this::closeEventLoops);
    }

    private void closeConnections() {
        ShutdownWait.stopAll(preparation::shutdownNow, this::closePeers, this::closeChannels);
        ShutdownWait.finish("network preparation and dials",
                ShutdownWait.executor(preparation), this::awaitDials);
        ShutdownWait.stopAll(this::closePeers, this::closeChannels);
        var workers = new ArrayList<>(peers);
        var waits = new ArrayList<ShutdownWait.Awaiter>(workers.size());
        for (var peer : workers) {
            var termination = peer.terminationFuture();
            waits.add(termination::await);
        }
        ShutdownWait.finish("network peer workers", waits.toArray(new ShutdownWait.Awaiter[0]));
        for (var peer : workers)
            requireSuccessful(peer.terminationFuture(), "network peer worker");
    }

    private void closePeers() {
        for (var peer : peers)
            peer.close();
    }

    private void closeChannels() {
        awaitSuccessful(channels.close(), "network channels");
    }

    private void closeEventLoops() {
        awaitSuccessful(io.shutdownGracefully(0, 5, TimeUnit.SECONDS), "network event loops");
    }

    static void awaitSuccessful(Future<?> future, String description) {
        ShutdownWait.finish(description, future::await);
        requireSuccessful(future, description);
    }

    private static void requireSuccessful(Future<?> future, String description) {
        if (!future.isSuccess())
            throw new IllegalStateException("Could not stop " + description, future.cause());
    }
}
