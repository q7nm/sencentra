package io.github.q7nm.sencentra.network.transport.netty;

import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.network.metrics.NetworkStatistics;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.protocol.FrameCodec;
import io.github.q7nm.sencentra.protocol.Packet;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.netty.util.concurrent.ImmediateEventExecutor;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Objects;

public final class NettyTransportCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    private static Packet packet(String request) {
        return new Packet(PacketType.PING, "a".repeat(64), "b".repeat(64),
                request, 0, List.of(), 0, JsonDecoding.createMapper().createObjectNode());
    }

    public static void main(String[] args) throws Exception {
        checkShutdownFailure();
        var loopback = InetAddress.getByName("127.0.0.1");
        checkExchange(loopback);
        checkCloseWaits(loopback, false);
        checkCloseWaits(loopback, true);
        var ipv6 = InetAddress.getByName("::1");
        if (supportsBind(ipv6)) {
            checkExchange(ipv6);
            System.out.println("Sencentra Netty IPv6 listener and dialer checks passed");
        } else {
            System.out.println("Sencentra Netty IPv6 check skipped: IPv6 loopback unavailable");
        }
        System.out.println("Sencentra Netty listener, dialer, endpoint filtering and shutdown checks passed");
    }

    private static void checkShutdownFailure() {
        var executor = ImmediateEventExecutor.INSTANCE;
        NettyTransport.awaitSuccessful(executor.newSucceededFuture(Boolean.TRUE), "test success");
        var cause = new IOException("Injected channel close failure");
        try {
            NettyTransport.awaitSuccessful(executor.newFailedFuture(cause), "test channels");
            throw new AssertionError("Failed shutdown future was accepted");
        } catch (IllegalStateException failure) {
            check(failure.getCause() == cause, "Shutdown future failure cause lost");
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
        try (var server = new NettyTransport(0, address, codec,
                packet -> {
                    if (!outboundPreparation) {
                        rejectSelfClose(Objects.requireNonNull(serverClose.get()));
                        block(entered, release);
                    }
                },
                errors::add, connection -> {
                    rejectSelfClose(Objects.requireNonNull(serverClose.get()));
                    tracked.add(connection);
                }, 2000, endpoint -> true);
                var client = new NettyTransport(0, address, codec, p -> {
                }, errors::add,
                        c -> {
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
                check(entered.await(5, TimeUnit.SECONDS), "Shutdown test worker not entered");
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
                check(connection.isClosed(), "Shutdown did not close channel");
                var repeatEntered = new CountDownLatch(1);
                repeated = CompletableFuture.runAsync(() -> {
                    repeatEntered.countDown();
                    closeTarget.run();
                }, command -> Thread.ofVirtual().start(command));
                check(repeatEntered.await(5, TimeUnit.SECONDS), "Repeated close did not enter");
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
        check(errors.isEmpty(), "Unexpected shutdown error: " + errors.peek());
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
        try (var server = new NettyTransport(0, address, codec, atServer::add,
                errors::add, incoming::add, 2000, endpoint -> true);
                var client = new NettyTransport(0, address, codec, atClient::add,
                        errors::add, connection -> {
                        }, 2000, endpoint -> endpoint.getPort() == server.getPort())) {
            server.start();
            check(server.isRunning() && server.getPort() > 0, "Listener not bound");
            try (var duplicate = new NettyTransport(server.getPort(), address, codec, p -> {
            },
                    errors::add, c -> {
                    }, 2000, endpoint -> true)) {
                try {
                    duplicate.start();
                    throw new AssertionError("Duplicate listener bound");
                } catch (IOException expected) {
                }
            }
            client.start();
            try {
                client.connect(address.getHostAddress(), client.getPort());
                throw new AssertionError("Disallowed endpoint accepted");
            } catch (IOException expected) {
                check(expected.getMessage().contains("No permitted endpoint"), "Endpoint filtering");
            }
            try (var outbound = client.connect(address.getHostAddress(), server.getPort())) {
                var inbound = incoming.poll(5, TimeUnit.SECONDS);
                if (inbound == null)
                    throw new AssertionError("Incoming connection not accepted");
                check(!inbound.isOutbound() && outbound.isOutbound(), "Direction");
                try (inbound) {
                    outbound.send(packet("client"));
                    check(packet("client").equals(atServer.poll(5, TimeUnit.SECONDS)), "Server receive");
                    inbound.send(packet("server"));
                    check(packet("server").equals(atClient.poll(5, TimeUnit.SECONDS)), "Client receive");
                }
            }
            try (var reconnected = client.connect(address.getHostAddress(), server.getPort())) {
                var inbound = incoming.poll(5, TimeUnit.SECONDS);
                if (inbound == null)
                    throw new AssertionError("Reconnection not accepted");
                try (inbound) {
                    reconnected.send(packet("reconnected"));
                    check(packet("reconnected").equals(atServer.poll(5, TimeUnit.SECONDS)),
                            "Reconnection did not transfer data");
                    client.close();
                    check(reconnected.isClosed() && !client.isRunning(), "Client transport did not close");
                }
            }
            try {
                client.connect(address.getHostAddress(), server.getPort());
                throw new AssertionError("Closed transport accepted dial");
            } catch (IOException expected) {
            }
            server.close();
            check(!server.isRunning(), "Server transport did not close");
        }
        check(errors.isEmpty(), "Unexpected transport error: " + errors.peek());
    }
}
