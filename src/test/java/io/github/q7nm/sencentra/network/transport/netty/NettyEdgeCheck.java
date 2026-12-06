package io.github.q7nm.sencentra.network.transport.netty;

import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class NettyEdgeCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        checkStalledWrite();
        checkCloseDuringPreparation();
        System.out.println("Sencentra Netty stalled-write deadline and pending preparation shutdown checks passed");
    }

    private static void checkStalledWrite() throws Exception {
        var address = InetAddress.getByName("127.0.0.1");
        var group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var statistics = new NetworkStatistics();
        var codec = new FrameCodec(statistics);
        var errors = new LinkedBlockingQueue<Throwable>();
        var callbacks = new AtomicInteger();
        var packet = new Packet(PacketType.PING, "a".repeat(64), "b".repeat(64),
                "stalled-write", 0, List.of(), 0,
                JsonDecoding.createMapper().createObjectNode().put("data", "x".repeat(900_000)));
        int frameBytes = codec.encodePayload(packet).length + FrameCodec.HEADER_SIZE;

        try (var listener = new ServerSocket()) {
            listener.setReceiveBufferSize(4096);
            listener.bind(new InetSocketAddress(address, 0));
            listener.setSoTimeout(5000);
            var channel = (SocketChannel) new Bootstrap().group(group)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.AUTO_READ, false)
                    .option(ChannelOption.SO_SNDBUF, 4096)
                    .option(ChannelOption.TCP_NODELAY, true)
                    .handler(new ChannelInboundHandlerAdapter())
                    .connect(new InetSocketAddress(address, listener.getLocalPort())).sync().channel();
            try (var remote = listener.accept();
                    var connection = new NettyPeerConnection(channel, codec, p -> {
                    }, errors::add, true)) {
                remote.setReceiveBufferSize(4096);
                connection.setCloseHandler(peer -> callbacks.incrementAndGet());
                check(NetworkLimits.AUTH_INPUT_BYTES_PER_SECOND > NetworkLimits.INPUT_BYTES_PER_SECOND
                        && NetworkLimits.DIRECT_FILE_BYTES_PER_SECOND < NetworkLimits.AUTH_INPUT_BYTES_PER_SECOND,
                        "Authenticated/direct rate separation");
                for (int i = 0; i < 8; i++)
                    check(connection.admitInboundFrame(1024 * 1024), "Pre-auth byte burst");
                check(!connection.admitInboundFrame(1024 * 1024), "Pre-auth limit removed");
                connection.markAuthenticated();
                for (int i = 0; i < 16; i++)
                    check(connection.admitInboundFrame(1024 * 1024), "Authenticated byte burst");
                connection.markAuthenticated();
                check(!connection.admitInboundFrame(1024 * 1024), "Repeat authentication reset byte budget");
                connection.setReadTimeoutMillis(0);
                connection.start();
                var write = new FutureTask<Integer>(() -> {
                    for (int successful = 0; successful < 8; successful++) {
                        long started = System.nanoTime();
                        try {
                            check(connection.send(packet) == frameBytes, "Unexpected wire byte count");
                        } catch (IOException expected) {
                            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                            check(elapsed >= NetworkLimits.WRITE_DEADLINE_MILLIS - 2000
                                    && elapsed <= NetworkLimits.WRITE_DEADLINE_MILLIS + 5000,
                                    "Unexpected stalled write failure at " + elapsed + " ms: " + expected
                                            + "; network error=" + errors.peek());
                            return successful;
                        }
                    }
                    throw new AssertionError("Eight large writes succeeded with a non-reading peer");
                });
                Thread.ofVirtual().start(write);
                int successful = write.get(30, TimeUnit.SECONDS);
                check(channel.closeFuture().awaitUninterruptibly(5000), "Stalled channel not closed");
                check(connection.terminationFuture().awaitUninterruptibly(5000), "Stalled peer worker not stopped");
                check(connection.isClosed() && callbacks.get() == 1, "Stalled peer close callback");
                check(statistics.snapshot().sentFrames() == successful
                        && statistics.snapshot().sentBytes() == (long) successful * frameBytes,
                        "Failed frame counted as sent");
            } finally {
                channel.close().awaitUninterruptibly(5000);
            }
        } finally {
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    private static void checkCloseDuringPreparation() throws Exception {
        var address = InetAddress.getByName("127.0.0.1");
        var codec = new FrameCodec(new NetworkStatistics());
        var errors = new LinkedBlockingQueue<Throwable>();
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var callbacks = new AtomicInteger();
        var pending = new AtomicReference<NettyPeerConnection>();

        try (var server = new NettyTransport(0, address, codec, p -> {
        }, errors::add, peer -> {
            pending.set((NettyPeerConnection) peer);
            peer.setCloseHandler(closed -> callbacks.incrementAndGet());
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException stopped) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Preparation interrupted", stopped);
            }
        }, 2000, endpoint -> true);
                var remote = new Socket()) {
            server.start();
            remote.connect(new InetSocketAddress(address, server.getPort()), 2000);
            try {
                check(entered.await(5, TimeUnit.SECONDS), "Preparation did not start");
                server.close();
                check(!server.isRunning(), "Listener still running");
                check(interrupted.await(1, TimeUnit.SECONDS), "Preparation not interrupted");
                var peer = pending.get();
                check(peer.isClosed(), "Pending peer still open");
                check(peer.terminationFuture().awaitUninterruptibly(5000), "Pending worker not stopped");
                check(callbacks.get() == 1, "Pending peer close callback");
                check(errors.isEmpty(), "Unexpected shutdown error: " + errors.peek());
            } finally {
                release.countDown();
            }
        }
    }
}
