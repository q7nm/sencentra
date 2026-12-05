package io.github.q7nm.sencentra.network.relay;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.Packet;
import org.jspecify.annotations.Nullable;

import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;

/**
 * Shared direct relay envelope and signature operations; signed payloads stay
 * service-specific.
 */
final class RelayProtocol {
    private RelayProtocol() {
    }

    static void requireDirect(Packet packet, String peerId, String localId, String error) {
        if (!peerId.equals(packet.sourceId()) || !localId.equals(packet.destinationId())
                || packet.requestId() == null || !packet.path().isEmpty()
                || packet.ttl() != 0 || packet.hopIndex() != 0) {
            throw new SecurityException(error);
        }
    }

    static byte[] sign(NodeIdentity identity, byte[] data) throws GeneralSecurityException {
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(identity.keyPair().getPrivate());
        signer.update(data);
        return signer.sign();
    }

    static boolean verify(PublicKey key, byte[] data, byte @Nullable [] signed) throws GeneralSecurityException {
        if (signed == null || signed.length != 64)
            return false;
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(data);
        return verifier.verify(signed);
    }
}
