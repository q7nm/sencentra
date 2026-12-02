package io.github.q7nm.spark.network.transport;

import io.github.q7nm.spark.network.discovery.NetworkAddresses;

import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.protocol.Packet;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.function.Consumer;
import java.util.function.Predicate;

public final class TcpClient implements TransportDialer {

    private final FrameCodec codec;
    private final Consumer<Packet> packetHandler;
    private final Consumer<Throwable> errorHandler;
    private final Consumer<PeerConnection> connectionHandler;
    private final int connectTimeout;
    private final Predicate<InetSocketAddress> endpointAllowed;

    public TcpClient(
            FrameCodec codec,
            Consumer<Packet> packetHandler,
            Consumer<Throwable> errorHandler,
            Consumer<PeerConnection> connectionHandler,
            int connectTimeout) {
        this(codec, packetHandler, errorHandler, connectionHandler, connectTimeout, endpoint -> true);
    }

    public TcpClient(
            FrameCodec codec,
            Consumer<Packet> packetHandler,
            Consumer<Throwable> errorHandler,
            Consumer<PeerConnection> connectionHandler,
            int connectTimeout,
            Predicate<InetSocketAddress> endpointAllowed) {
        if (codec == null || packetHandler == null
                || errorHandler == null || connectionHandler == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        if (connectTimeout <= 0) {
            throw new IllegalArgumentException("Invalid connection timeout");
        }

        this.codec = codec;
        this.packetHandler = packetHandler;
        this.errorHandler = errorHandler;
        this.connectionHandler = connectionHandler;
        this.connectTimeout = connectTimeout;
        this.endpointAllowed = java.util.Objects.requireNonNull(endpointAllowed);
    }

    public PeerConnection connect(String host, int port) throws IOException {
        return connect(host, port, connectionHandler, connectTimeout);
    }

    public PeerConnection connect(String host, int port,
            Consumer<PeerConnection> handler, int timeout) throws IOException {
        if (handler == null || timeout <= 0) {
            throw new IllegalArgumentException("Invalid connection options");
        }
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Host must not be empty");
        }

        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid port");
        }

        var addresses = NetworkAddresses.resolve(host).stream()
                .filter(address -> endpointAllowed.test(new InetSocketAddress(address, port)))
                .toList();
        if (addresses.isEmpty()) throw new IOException("No permitted endpoint: " + host + ":" + port);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeout);
        IOException failure = new IOException("No reachable address: " + host);
        for (int i = 0; i < addresses.size(); i++) {
            long remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) break;
            int attempt = (int) Math.max(1, remaining / (addresses.size() - i));
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(addresses.get(i), port), attempt);
            } catch (IOException exception) {
                failure = exception;
                socket.close();
                continue;
            }

            try {
                socket.setTcpNoDelay(true);
                PeerConnection connection = new SocketPeerConnection(
                        socket, codec, packetHandler, errorHandler, true);
                handler.accept(connection);
                connection.start();
                return connection;
            } catch (IOException | RuntimeException e) {
                try {
                    socket.close();
                } catch (IOException closeError) {
                    e.addSuppressed(closeError);
                }
                throw e;
            }
        }
        throw failure;
    }
}
