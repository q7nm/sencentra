package io.github.q7nm.sencentra.security.session;

import java.util.Arrays;
import java.util.List;

public final class SessionKeys implements AutoCloseable {

    private final byte[] sendKey;
    private final byte[] receiveKey;
    private boolean closed;

    public SessionKeys(byte[] sendKey, byte[] receiveKey) {
        if (sendKey == null || sendKey.length != 32 || receiveKey == null || receiveKey.length != 32) {
            throw new IllegalArgumentException("Invalid session keys");
        }
        this.sendKey = sendKey.clone();
        this.receiveKey = receiveKey.clone();
    }

    public synchronized byte[] sendKey() {
        requireOpen();
        return sendKey.clone();
    }

    public synchronized byte[] receiveKey() {
        requireOpen();
        return receiveKey.clone();
    }

    public synchronized ReceiveKeys receiveKeys() {
        requireOpen();
        return new ReceiveKeys(List.of(receiveKey.clone()));
    }

    synchronized SessionKeys copy() {
        requireOpen();
        return new SessionKeys(sendKey, receiveKey);
    }

    @Override
    public synchronized void close() {
        Arrays.fill(sendKey, (byte) 0);
        Arrays.fill(receiveKey, (byte) 0);
        closed = true;
    }

    private void requireOpen() {
        if (closed)
            throw new IllegalStateException("Session keys are closed");
    }
}
