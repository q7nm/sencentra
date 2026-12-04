package io.github.q7nm.sencentra.identity;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.HexFormat;

public final class IdentityManager {

    private final IdentityStorage storage;

    public IdentityManager(IdentityStorage storage) {
        if (storage == null) {
            throw new IllegalArgumentException("Identity storage must not be null");
        }
        this.storage = storage;
    }

    public NodeIdentity createIdentity()
            throws IOException, GeneralSecurityException {

        if (storage.exists()) {
            throw new IOException("Identity already exists");
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
        KeyPair keyPair = generator.generateKeyPair();

        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(keyPair.getPublic().getEncoded());

        NodeIdentity identity = new NodeIdentity(
                HexFormat.of().formatHex(hash),
                keyPair);

        storage.save(identity);
        return identity;
    }

    public NodeIdentity loadIdentity()
            throws IOException, GeneralSecurityException {

        if (!storage.exists()) {
            throw new NoSuchFileException("Identity file does not exist");
        }

        return storage.load();
    }
}
