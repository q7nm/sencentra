package io.github.q7nm.sencentra.security.session;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.HexFormat;

public class HelloService {

    private final SecureRandom secureRandom;

    public HelloService() {
        this.secureRandom = new SecureRandom();
    }

    public HelloSession createHello(NodeIdentity identity)
            throws GeneralSecurityException {

        if (identity == null || identity.keyPair() == null) {
            throw new IllegalArgumentException("Invalid node identity");
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("X25519");

        KeyPair ephemeralKeyPair = generator.generateKeyPair();

        byte[] nonce = new byte[32];
        secureRandom.nextBytes(nonce);

        HelloPayload payload = new HelloPayload(
                identity.nodeId(),
                identity.keyPair().getPublic().getEncoded(),
                nonce,
                ephemeralKeyPair.getPublic().getEncoded());

        return new HelloSession(payload, ephemeralKeyPair);
    }

    public VerifiedHello verifyHello(HelloPayload payload)
            throws GeneralSecurityException {

        if (payload == null) {
            throw new IllegalArgumentException("Payload must not be null");
        }

        KeyFactory ed25519Factory = KeyFactory.getInstance("Ed25519");

        PublicKey identityPublicKey = ed25519Factory.generatePublic(
                new X509EncodedKeySpec(payload.publicKey()));

        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(identityPublicKey.getEncoded());

        String calculatedNodeId = HexFormat.of().formatHex(hash);

        if (!calculatedNodeId.equals(payload.nodeId())) {
            throw new GeneralSecurityException(
                    "Node ID does not match public key");
        }

        KeyFactory x25519Factory = KeyFactory.getInstance("X25519");

        PublicKey ephemeralPublicKey = x25519Factory.generatePublic(
                new X509EncodedKeySpec(payload.ephemeralPublicKey()));

        return new VerifiedHello(
                payload,
                identityPublicKey,
                ephemeralPublicKey);
    }
}
