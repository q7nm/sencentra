package io.github.q7nm.sencentra.network.transport.netty;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.codec.FrameCodec;
import io.netty.util.concurrent.ImmediateEventExecutor;

@Tag("integration")
@Tag("core-hardening")
@Timeout(180)
final class NettyTransportIT {

    private static Packet packet(String request) {
        return new Packet(PacketType.PING, "a".repeat(64), "b".repeat(64), request, 0, List.of(), 0,
                JsonDecoding.createMapper().createObjectNode());
    }

    @ParameterizedTest
    @ValueSource(strings = { "127.0.0.1", "::1" })
    void exchangesFramesOnLoopback(String host) throws Exception {
        var address = InetAddress.getByName(host);
        assumeTrue(supportsBind(address), () -> "Loopback address unavailable: " + host);
        checkExchange(address);
    }

    @ParameterizedTest(name = "outbound preparation: {0}")
    @ValueSource(booleans = { false, true })
    void closeWaitsForPreparation(boolean outbound) throws Exception {
        checkCloseWaits(InetAddress.getByName("127.0.0.1"), outbound);
    }

    @Test
    void shutdownPropagatesTheChannelFailure() {
        var executor = ImmediateEventExecutor.INSTANCE;
        NettyTransport.awaitSuccessful(executor.newSucceededFuture(Boolean.TRUE), "test success");
        var cause = new IOException("Injected channel close failure");
        try {
            NettyTransport.awaitSuccessful(executor.newFailedFuture(cause), "test channels");
            throw new AssertionError("Failed shutdown future was accepted");
        } catch (IllegalStateException failure) {
            assertTrue(failure.getCause() == cause, "Shutdown future failure cause lost");
        }
    }

    private static void rejectSelfClose(Runnable close) {
        try {
            close.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError("Transport accepted shutdown from its own worker");
    }

    private static void block(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        boolean interrupted = false;
        try {
            for (;;) {
                try {
                    release.await();
                    return;
                } catch (InterruptedException error) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    private static void checkCloseWaits(InetAddress address, boolean outboundPreparation) throws Exception {
        var codec = new FrameCodec(new NetworkStatistics());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var errors = new LinkedBlockingQueue<Throwable>();
        var tracked = new LinkedBlockingQueue<PeerConnection>();
        var serverClose = new AtomicReference<Runnable>();
        try (var server = new NettyTransport(0, address, codec, packet -> {
            if (!outboundPreparation) {
                rejectSelfClose(Objects.requireNonNull(serverClose.get()));
                block(entered, release);
            }
        }, errors::add, connection -> {
            rejectSelfClose(Objects.requireNonNull(serverClose.get()));
            tracked.add(connection);
        }, 2000, endpoint -> true); var client = new NettyTransport(0, address, codec, p -> {
        }, errors::add, c -> {
        }, 2000, endpoint -> true)) {
            serverClose.set(server::close);
            server.start();
            var dial = CompletableFuture.runAsync(() -> {
                try {
                    var peer = client.connect(address.getHostAddress(), server.getPort(), connection -> {
                        if (outboundPreparation) {
                            rejectSelfClose(client::close);
                            tracked.add(connection);
                            block(entered, release);
                        }
                    }, 2000);
                    if (!outboundPreparation)
                        peer.send(packet("blocked"));
                } catch (IOException | IllegalStateException expected) {
                    if (!outboundPreparation)
                        throw new AssertionError(expected);
                }
            }, command -> Thread.ofVirtual().start(command));
            CompletableFuture<Void> closing = null;
            CompletableFuture<Void> repeated = null;
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS), "Shutdown test worker not entered");
                Runnable closeTarget = outboundPreparation ? client::close : server::close;
                PeerConnection connection;
                do {
                    connection = tracked.poll(5, TimeUnit.SECONDS);
                    if (connection == null)
                        throw new AssertionError("Shutdown test connection missing");
                } while (connection.isOutbound() != outboundPreparation);
                closing = CompletableFuture.runAsync(closeTarget, command -> Thread.ofVirtual().start(command));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!connection.isClosed() && System.nanoTime() < deadline)
                    Thread.sleep(10);
                assertTrue(connection.isClosed(), "Shutdown did not close channel");
                var repeatEntered = new CountDownLatch(1);
                repeated = CompletableFuture.runAsync(() -> {
                    repeatEntered.countDown();
                    closeTarget.run();
                }, command -> Thread.ofVirtual().start(command));
                assertTrue(repeatEntered.await(5, TimeUnit.SECONDS), "Repeated close did not enter");
                try {
                    repeated.get(100, TimeUnit.MILLISECONDS);
                    throw new AssertionError("Repeated close returned before worker finished");
                } catch (TimeoutException expected) {
                }
                try {
                    closing.get(5500, TimeUnit.MILLISECONDS);
                    throw new AssertionError("Transport returned while a worker was still active");
                } catch (TimeoutException expected) {
                }
            } finally {
                release.countDown();
                if (closing != null)
                    closing.get(10, TimeUnit.SECONDS);
                if (repeated != null)
                    repeated.get(10, TimeUnit.SECONDS);
                dial.get(10, TimeUnit.SECONDS);
            }
        }
        assertTrue(errors.isEmpty(), "Unexpected shutdown error: " + errors.peek());
    }

    private static boolean supportsBind(InetAddress address) {
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress(address, 0));
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static void checkExchange(InetAddress address) throws Exception {
        var codec = new FrameCodec(new NetworkStatistics());
        var errors = new LinkedBlockingQueue<Throwable>();
        var incoming = new LinkedBlockingQueue<PeerConnection>();
        var atServer = new LinkedBlockingQueue<Packet>();
        var atClient = new LinkedBlockingQueue<Packet>();
        try (var server = new NettyTransport(0, address, codec, atServer::add, errors::add, incoming::add, 2000,
                endpoint -> true);
                var client = new NettyTransport(0, address, codec, atClient::add, errors::add, connection -> {
                }, 2000, endpoint -> endpoint.getPort() == server.getPort())) {
            server.start();
            assertTrue(server.isRunning() && server.getPort() > 0, "Listener not bound");
            try (var duplicate = new NettyTransport(server.getPort(), address, codec, p -> {
            }, errors::add, c -> {
            }, 2000, endpoint -> true)) {
                try {
                    duplicate.start();
                    throw new AssertionError("Duplicate listener bound");
                } catch (IOException expected) {
                }
            }
            client.start();
            try {
                client.connect(address.getHostAddress(), client.getPort(), _ -> {
                }, 2000);
                throw new AssertionError("Disallowed endpoint accepted");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("No permitted endpoint"), "Endpoint filtering");
            }
            try (var outbound = client.connect(address.getHostAddress(), server.getPort(), _ -> {
            }, 2000)) {
                var inbound = incoming.poll(5, TimeUnit.SECONDS);
                if (inbound == null)
                    throw new AssertionError("Incoming connection not accepted");
                assertTrue(!inbound.isOutbound() && outbound.isOutbound(), "Direction");
                try (inbound) {
                    outbound.send(packet("client"));
                    assertTrue(packet("client").equals(atServer.poll(5, TimeUnit.SECONDS)), "Server receive");
                    inbound.send(packet("server"));
                    assertTrue(packet("server").equals(atClient.poll(5, TimeUnit.SECONDS)), "Client receive");
                }
            }
            try (var reconnected = client.connect(address.getHostAddress(), server.getPort(), _ -> {
            }, 2000)) {
                var inbound = incoming.poll(5, TimeUnit.SECONDS);
                if (inbound == null)
                    throw new AssertionError("Reconnection not accepted");
                try (inbound) {
                    reconnected.send(packet("reconnected"));
                    assertTrue(packet("reconnected").equals(atServer.poll(5, TimeUnit.SECONDS)),
                            "Reconnection did not transfer data");
                    client.close();
                    assertTrue(reconnected.isClosed() && !client.isRunning(), "Client transport did not close");
                }
            }
            try {
                client.connect(address.getHostAddress(), server.getPort(), _ -> {
                }, 2000);
                throw new AssertionError("Closed transport accepted dial");
            } catch (IOException expected) {
            }
            server.close();
            assertTrue(!server.isRunning(), "Server transport did not close");
        }
        assertTrue(errors.isEmpty(), "Unexpected transport error: " + errors.peek());
    }
}
