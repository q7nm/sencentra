package io.github.q7nm.spark.network.transport;

import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.protocol.Packet;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.function.Consumer;

public final class TcpServer implements TransportListener {

    private final int port;
    private final InetAddress bindAddress;
    private final FrameCodec codec;
    private final Consumer<Packet> packetHandler;
    private final Consumer<Throwable> errorHandler;
    private final Consumer<PeerConnection> connectionHandler;

    private ServerSocket serverSocket;
    private Thread acceptThread;

    private volatile boolean running;

    public TcpServer(
            int port,
            InetAddress bindAddress,
            FrameCodec codec,
            Consumer<Packet> packetHandler,
            Consumer<Throwable> errorHandler,
            Consumer<PeerConnection> connectionHandler) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid port");
        }

        if (codec == null || packetHandler == null
                || errorHandler == null || connectionHandler == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        this.port = port;
        this.bindAddress = bindAddress;
        this.codec = codec;
        this.packetHandler = packetHandler;
        this.errorHandler = errorHandler;
        this.connectionHandler = connectionHandler;
    }

    public synchronized void start() throws IOException {
        if (running) {
            throw new IllegalStateException("Server already started");
        }

        ServerSocket candidate = new ServerSocket();
        try {
            candidate.bind(new InetSocketAddress(bindAddress, port));
        } catch (IOException | RuntimeException exception) {
            candidate.close();
            throw exception;
        }
        serverSocket = candidate;
        running = true;

        acceptThread = new Thread(this::acceptLoop);
        acceptThread.setName("spark-tcp-server");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        while (running) {
            Socket socket = null;

            try {
                socket = serverSocket.accept();
                socket.setTcpNoDelay(true);

                PeerConnection connection = new SocketPeerConnection(
                        socket,
                        codec,
                        packetHandler,
                        errorHandler);

                connectionHandler.accept(connection);
                connection.start();

            } catch (SocketException e) {
                if (running) {
                    errorHandler.accept(e);
                }
            } catch (IOException | RuntimeException e) {
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException closeError) {
                        errorHandler.accept(closeError);
                    }
                }

                if (running) {
                    errorHandler.accept(e);
                }
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        if (serverSocket == null) {
            return -1;
        }

        return serverSocket.getLocalPort();
    }

    @Override
    public synchronized void close() {
        if (!running) {
            return;
        }

        running = false;

        try {
            serverSocket.close();
        } catch (IOException e) {
            errorHandler.accept(e);
        }
    }
}
