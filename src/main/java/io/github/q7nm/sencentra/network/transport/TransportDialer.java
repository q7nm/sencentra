package io.github.q7nm.sencentra.network.transport;

import java.io.IOException;
import java.util.function.Consumer;

public interface TransportDialer {

    PeerConnection connect(String host, int port) throws IOException;

    PeerConnection connect(String host, int port, Consumer<PeerConnection> handler, int timeout)
            throws IOException;
}
