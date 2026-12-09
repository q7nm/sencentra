package io.github.q7nm.sencentra.network.transport.netty;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.StreamFrameCodec;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.codec.FrameCodec;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.timeout.ReadTimeoutException;

@Tag("integration")
@Tag("core-hardening")
@Timeout(180)
final class NettyConnectionIT {

    private static Packet packet(String request) {
        return new Packet(PacketType.PING, "a".repeat(64), "b".repeat(64), request, 0, List.of(), 0,
                JsonDecoding.createMapper().createObjectNode());
    }

    @Test
    void dispatchesInOrderAndKeepsWritesIndependent() throws Exception {
        var group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        var statistics = new NetworkStatistics();
        var codec = new FrameCodec(statistics);
        var rawCodec = new StreamFrameCodec(new NetworkStatistics());
        var errors = new LinkedBlockingQueue<Throwable>();
        var received = new LinkedBlockingQueue<String>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var closeCount = new AtomicInteger();
        var readCount = new AtomicInteger();
        var reference = new AtomicReference<NettyPeerConnection>();

        try (var listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            listener.setSoTimeout(5000);
            var channel = (SocketChannel) new Bootstrap().group(group).channel(NioSocketChannel.class)
                    .option(ChannelOption.AUTO_READ, false).handler(new ChannelInboundHandlerAdapter() {

                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            readCount.incrementAndGet();
                            ctx.fireChannelRead(msg);
                        }
                    }).connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), listener.getLocalPort())).sync()
                    .channel();
            try (var remote = listener.accept(); var connection = new NettyPeerConnection(channel, codec, p -> {
            }, errors::add, true)) {
                reference.set(connection);
                remote.setSoTimeout(5000);
                connection.setCloseHandler(peer -> {
                    assertTrue(!channel.eventLoop().inEventLoop(), "Close callback on I/O loop");
                    closeCount.incrementAndGet();
                    closed.countDown();
                });
                connection.setPacketHandler(p -> {
                    assertTrue(!channel.eventLoop().inEventLoop(), "Packet handler on I/O loop");
                    received.add(p.requestId());
                    if (p.requestId().equals("first")) {
                        entered.countDown();
                        try {
                            assertTrue(release.await(20, TimeUnit.SECONDS), "Test worker did not resume");
                        } catch (InterruptedException failure) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(failure);
                        }
                        reference.get().markAuthenticated();
                        try {
                            reference.get().send(packet("worker-reply"));
                        } catch (IOException failure) {
                            throw new IllegalStateException("Send from packet handler failed", failure);
                        }
                    }
                });
                connection.enableKeepAlive();
                connection.setReadTimeoutMillis(5000);
                assertTrue(connection.isOutbound() && connection.isOpen(), "Open connection state");
                assertTrue(connection.remoteIpAddress().isLoopbackAddress(), "Remote address");
                assertTrue(connection.send(packet("denied"), n -> false) == 0, "Denied send");
                int bytes = connection.send(packet("before-start"));
                assertTrue(rawCodec.read(remote.getInputStream()).requestId().equals("before-start"),
                        "Send before start failed");
                assertTrue(statistics.snapshot().sentFrames() == 1 && statistics.snapshot().sentBytes() == bytes,
                        "Write accounting");

                var wire = new ByteArrayOutputStream();
                rawCodec.write(wire, packet("first"));
                rawCodec.write(wire, packet("second"));
                remote.getOutputStream().write(wire.toByteArray());
                remote.getOutputStream().flush();
                assertTrue(!entered.await(150, TimeUnit.MILLISECONDS), "Read before start");
                connection.start();
                assertTrue(entered.await(5, TimeUnit.SECONDS), "First packet not processed");
                assertTrue("first".equals(received.poll(1, TimeUnit.SECONDS)), "First packet order");
                assertTrue(received.isEmpty(), "Second packet bypassed first handler");
                int readsWhileBlocked = readCount.get();
                rawCodec.write(remote.getOutputStream(), packet("queued-during-handler"));
                connection.setReadTimeoutMillis(200);
                channel.eventLoop().submit(() -> {
                }).get(2, TimeUnit.SECONDS);
                Thread.sleep(500);
                assertTrue(connection.isOpen() && errors.isEmpty(), "Application work counted as read idle");
                assertTrue(readCount.get() == readsWhileBlocked, "Socket read while previous batch was processing");
                connection.setReadTimeoutMillis(5000);
                assertTrue(channel.eventLoop().submit(() -> true).get(2, TimeUnit.SECONDS),
                        "I/O loop blocked by packet handler");

                var independentWrite = new FutureTask<>(() -> connection.send(packet("during-handler")));
                Thread.ofVirtual().start(independentWrite);
                try {
                    assertTrue(independentWrite.get(3, TimeUnit.SECONDS) > 0, "Independent write did not complete");
                    assertTrue(rawCodec.read(remote.getInputStream()).requestId().equals("during-handler"),
                            "Write blocked by inbound worker");
                } finally {
                    release.countDown();
                }
                assertTrue(rawCodec.read(remote.getInputStream()).requestId().equals("worker-reply"),
                        "Send from packet handler did not complete");
                assertTrue("second".equals(received.poll(5, TimeUnit.SECONDS)),
                        "Second packet lost; error=" + errors.peek() + ", open=" + connection.isOpen());
                assertTrue("queued-during-handler".equals(received.poll(5, TimeUnit.SECONDS)),
                        "Packet queued during handler was lost");
                var largePayload = JsonDecoding.createMapper().createObjectNode().put("data", "x".repeat(200_000));
                var large = new Packet(PacketType.PING, "a".repeat(64), "b".repeat(64), "large", 0, List.of(), 0,
                        largePayload);
                rawCodec.write(remote.getOutputStream(), large);
                assertTrue("large".equals(received.poll(5, TimeUnit.SECONDS)),
                        "Frame spanning multiple manual reads was lost");
                var adjacent = new ByteArrayOutputStream();
                for (int i = 0; i < 32; i++)
                    rawCodec.write(adjacent, packet("batch-" + i));
                rawCodec.write(adjacent, large);
                remote.getOutputStream().write(adjacent.toByteArray());
                remote.getOutputStream().flush();
                for (int i = 0; i < 32; i++)
                    assertTrue(("batch-" + i).equals(received.poll(5, TimeUnit.SECONDS)), "Batch packet order");
                assertTrue("large".equals(received.poll(5, TimeUnit.SECONDS)), "Fragmented trailing frame lost");
                assertTrue(statistics.snapshot().receivedFrames() == 37, "Read accounting");
                assertTrue(errors.isEmpty(), "Unexpected transport error: " + errors.peek());
                assertTrue(channel.eventLoop().submit(() -> {
                    try {
                        connection.send(packet("event-loop"));
                        return false;
                    } catch (IOException expected) {
                        return true;
                    }
                }).get(2, TimeUnit.SECONDS), "Synchronous send allowed on I/O loop");
                connection.setReadTimeoutMillis(250);
                assertTrue(errors.poll(5, TimeUnit.SECONDS) instanceof ReadTimeoutException,
                        "Updated Netty idle read timeout did not fire");
                assertTrue(closed.await(5, TimeUnit.SECONDS), "Close callback missing");
                connection.close();
                connection.close();
                assertTrue(closeCount.get() == 1 && connection.isClosed(), "Close not idempotent");
                try {
                    connection.send(packet("closed"));
                    throw new AssertionError("Closed connection accepted write");
                } catch (IOException expected) {
                }
            } finally {
                release.countDown();
                channel.close().awaitUninterruptibly(5000);
            }
        } finally {
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }
}
