package io.github.q7nm.sencentra.security.session;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

public final class ReceiveKeys implements AutoCloseable {

    private final List<byte[]> keys;
    private boolean closed;

    ReceiveKeys(List<byte[]> keys) {
        if (keys.isEmpty())
            throw new IllegalArgumentException("No receive keys");
        this.keys = List.copyOf(keys);
    }

    synchronized List<byte[]> copy() {
        if (closed)
            throw new IllegalStateException("Receive keys are closed");
        return keys.stream().map(key -> Objects.requireNonNull(key).clone()).toList();
    }

    @Override
    public synchronized void close() {
        keys.forEach(key -> Arrays.fill(key, (byte) 0));
        closed = true;
    }
}
