package io.github.q7nm.sencentra.security.session;

public record SessionKeys(byte[] sendKey, byte[] receiveKey) {
    
    public SessionKeys {
        if (sendKey == null || sendKey.length != 32
                || receiveKey == null || receiveKey.length != 32) {
            throw new IllegalArgumentException("Invalid session keys");
        }

        sendKey = sendKey.clone();
        receiveKey = receiveKey.clone();
    }

    @Override
    public byte[] sendKey() {
        return sendKey.clone();
    }

    @Override
    public byte[] receiveKey() {
        return receiveKey.clone();
    }
}
