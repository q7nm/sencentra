package io.github.q7nm.spark.network.transport.netty;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.network.metrics.NetworkStatistics;
import io.github.q7nm.spark.network.transport.PeerConnection;
import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.protocol.Packet;
import io.github.q7nm.spark.protocol.PacketType;

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class NettyTransportCheck {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static Packet packet(String request) {
        return new Packet(PacketType.PING, "a".repeat(64), "b".repeat(64),
                request, 0, List.of(), 0, new ObjectMapper().createObjectNode());
    }

    public static void main(String[] args) throws Exception {
        var address = InetAddress.getLoopbackAddress();
        var codec = new FrameCodec(new NetworkStatistics());
        var errors = new LinkedBlockingQueue<Throwable>();
        var incoming = new LinkedBlockingQueue<PeerConnection>();
        var atServer = new LinkedBlockingQueue<Packet>();
        var atClient = new LinkedBlockingQueue<Packet>();
        try (var server = new NettyTransport(0, address, codec, atServer::add,
                    errors::add, incoming::add, 2000, endpoint -> true);
             var client = new NettyTransport(0, address, codec, atClient::add,
                    errors::add, connection -> {}, 2000, endpoint -> endpoint.getPort() == server.getPort())) {
            server.start();
            check(server.isRunning() && server.getPort() > 0, "Listener not bound");
            try (var duplicate = new NettyTransport(server.getPort(), address, codec, p -> {},
                    errors::add, c -> {}, 2000, endpoint -> true)) {
                try {
                    duplicate.start();
                    throw new AssertionError("Duplicate listener bound");
                } catch (IOException expected) {}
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
                check(inbound != null && !inbound.isOutbound() && outbound.isOutbound(), "Direction");
                try (inbound) {
                    outbound.send(packet("client"));
                    check(packet("client").equals(atServer.poll(5, TimeUnit.SECONDS)), "Server receive");
                    inbound.send(packet("server"));
                    check(packet("server").equals(atClient.poll(5, TimeUnit.SECONDS)), "Client receive");
                    client.close();
                    check(outbound.isClosed() && !client.isRunning(), "Client transport did not close");
                }
            }
            try {
                client.connect(address.getHostAddress(), server.getPort());
                throw new AssertionError("Closed transport accepted dial");
            } catch (IOException expected) {}
            server.close();
            check(!server.isRunning(), "Server transport did not close");
        }
        check(errors.isEmpty(), "Unexpected transport error: " + errors.peek());
        System.out.println("SPARK Netty listener, dialer, endpoint filtering and shutdown checks passed");
    }
}
