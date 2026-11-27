
package io.github.q7nm.spark.identity;

import java.io.IOException;
import java.nio.file.NoSuchFileException;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;

import java.util.HexFormat;

public class IdentityManager {

    private final IdentityStorage storage;

    public IdentityManager(IdentityStorage storage) {
        this.storage = storage;
    }

    public NodeIdentity createIdentity(char[] password)
            throws IOException, GeneralSecurityException {

        if (storage.exists()) {
            throw new IOException("Identity already exists");
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");

        KeyPair keyPair = generator.generateKeyPair();

        byte[] publicKey = keyPair.getPublic().getEncoded();

        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(publicKey);

        String nodeId = HexFormat.of().formatHex(hash);

        NodeIdentity identity = new NodeIdentity(nodeId, keyPair);

        storage.save(identity, password);

        return identity;
    }

    public NodeIdentity loadIdentity(char[] password)
            throws IOException, GeneralSecurityException {

        if (!storage.exists()) {
            throw new NoSuchFileException("Identity file does not exist");
        }

        return storage.load(password);
    }
}
