package io.github.q7nm.sencentra.network.transport;

import java.io.IOException;

public interface TransportListener extends AutoCloseable {

    void start() throws IOException;

    boolean isRunning();

    int getPort();

    @Override
    void close();
}
