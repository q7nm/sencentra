package io.github.q7nm.sencentra.security.session;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.payload.handshake.AuthPayload;
import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.HexFormat;

public class AuthService {

    public AuthPayload createAuth(
            NodeIdentity localIdentity,
            HelloPayload localHello,
            VerifiedHello remoteHello) throws GeneralSecurityException, IOException {

        validateLocalIdentity(localIdentity, localHello);

        if (remoteHello == null) {
            throw new IllegalArgumentException("Remote hello must not be null");
        }

        HelloPayload remotePayload = remoteHello.payload();

        if (localIdentity.nodeId().equals(remotePayload.nodeId())) {
            throw new GeneralSecurityException("Cannot authenticate self");
        }

        byte[] transcript = HandshakeTranscript.create(localHello, remotePayload);

        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(localIdentity.keyPair().getPrivate());
        signer.update(transcript);

        return new AuthPayload(
                localIdentity.nodeId(),
                signer.sign());
    }

    public void verifyAuth(
            AuthPayload authPayload,
            VerifiedHello remoteHello,
            HelloPayload localHello) throws GeneralSecurityException, IOException {

        if (authPayload == null || remoteHello == null || localHello == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        HelloPayload remotePayload = remoteHello.payload();

        if (!authPayload.signerNodeId().equals(remotePayload.nodeId())) {
            throw new GeneralSecurityException("Signer ID mismatch");
        }

        byte[] transcript = HandshakeTranscript.create(localHello, remotePayload);

        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(remoteHello.identityPublicKey());
        verifier.update(transcript);

        if (!verifier.verify(authPayload.signature())) {
            throw new GeneralSecurityException("Invalid authentication signature");
        }
    }

    private void validateLocalIdentity(
            NodeIdentity identity,
            HelloPayload localHello) throws GeneralSecurityException {

        if (identity == null || localHello == null
                || identity.keyPair() == null) {
            throw new IllegalArgumentException("Invalid local identity");
        }

        byte[] publicKey = identity.keyPair().getPublic().getEncoded();

        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(publicKey);

        String calculatedNodeId = HexFormat.of().formatHex(hash);

        if (!calculatedNodeId.equals(identity.nodeId())
                || !identity.nodeId().equals(localHello.nodeId())
                || !MessageDigest.isEqual(
                        publicKey,
                        localHello.publicKey())) {
            throw new GeneralSecurityException("Local identity mismatch");
        }
    }
}
