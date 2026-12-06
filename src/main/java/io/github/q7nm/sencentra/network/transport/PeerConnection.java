package io.github.q7nm.sencentra.network.transport;

import io.github.q7nm.sencentra.protocol.Packet;

import java.io.IOException;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

public interface PeerConnection extends AutoCloseable {

    boolean isOutbound();

    InetAddress remoteIpAddress();

    SocketAddress remoteAddress();

    void enableKeepAlive() throws IOException;

    void setReadTimeoutMillis(int timeoutMillis) throws IOException;

    void setPacketHandler(Consumer<Packet> packetHandler);

    void setCloseHandler(Consumer<PeerConnection> closeHandler);

    void markAuthenticated();

    void start();

    int send(Packet packet) throws IOException;

    int send(Packet packet, IntPredicate admitFrame) throws IOException;

    boolean isOpen();

    boolean isClosed();

    @Override
    void close();
}
