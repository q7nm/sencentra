package io.github.q7nm.sencentra.security.session;

import io.github.q7nm.sencentra.protocol.payload.handshake.HelloPayload;

import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;

public class KeyAgreementService {

    private static final String HMAC_ALGORITHM = "HmacSHA256";

    public SessionKeys deriveKeys(
            HelloSession localSession,
            VerifiedHello remoteHello) throws GeneralSecurityException, IOException {

        if (localSession == null || remoteHello == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        HelloPayload localPayload = localSession.payload();
        HelloPayload remotePayload = remoteHello.payload();

        if (localPayload.nodeId().equals(remotePayload.nodeId())) {
            throw new GeneralSecurityException("Cannot derive keys with self");
        }

        byte[] localPublicKey = localSession.ephemeralKeyPair().getPublic().getEncoded();

        if (!MessageDigest.isEqual(
                localPublicKey,
                localPayload.ephemeralPublicKey())) {
            throw new GeneralSecurityException("Local ephemeral key mismatch");
        }

        KeyAgreement agreement = KeyAgreement.getInstance("X25519");

        agreement.init(localSession.ephemeralKeyPair().getPrivate());
        agreement.doPhase(remoteHello.ephemeralPublicKey(), true);

        byte[] sharedSecret = agreement.generateSecret();

        byte[] transcript = HandshakeTranscript.create(
                localPayload,
                remotePayload);

        byte[] salt = MessageDigest.getInstance("SHA-256")
                .digest(transcript);

        byte[] pseudoRandomKey = null;
        byte[] firstToSecond = null, secondToFirst = null;

        try {
            pseudoRandomKey = hkdfExtract(salt, sharedSecret);

            String localId = localPayload.nodeId();
            String remoteId = remotePayload.nodeId();

            String firstId = localId.compareTo(remoteId) < 0
                    ? localId
                    : remoteId;

            String secondId = localId.compareTo(remoteId) < 0
                    ? remoteId
                    : localId;

            firstToSecond = hkdfExpand(
                    pseudoRandomKey,
                    "SENCENTRA-AES-256-GCM-V1|" + firstId + "|" + secondId);

            secondToFirst = hkdfExpand(
                    pseudoRandomKey,
                    "SENCENTRA-AES-256-GCM-V1|" + secondId + "|" + firstId);

            if (localId.equals(firstId)) {
                return new SessionKeys(firstToSecond, secondToFirst);
            }

            return new SessionKeys(secondToFirst, firstToSecond);

        } finally {
            Arrays.fill(sharedSecret, (byte) 0);
            if (firstToSecond != null)
                Arrays.fill(firstToSecond, (byte) 0);
            if (secondToFirst != null)
                Arrays.fill(secondToFirst, (byte) 0);

            if (pseudoRandomKey != null) {
                Arrays.fill(pseudoRandomKey, (byte) 0);
            }
        }
    }

    private byte[] hkdfExtract(byte[] salt, byte[] inputKeyMaterial)
            throws GeneralSecurityException {

        Mac mac = Mac.getInstance(HMAC_ALGORITHM);
        mac.init(new SecretKeySpec(salt, HMAC_ALGORITHM));

        return mac.doFinal(inputKeyMaterial);
    }

    private byte[] hkdfExpand(byte[] pseudoRandomKey, String info)
            throws GeneralSecurityException {

        Mac mac = Mac.getInstance(HMAC_ALGORITHM);
        mac.init(new SecretKeySpec(pseudoRandomKey, HMAC_ALGORITHM));

        byte[] infoBytes = info.getBytes(StandardCharsets.UTF_8);
        mac.update(infoBytes);
        mac.update((byte) 1);

        return mac.doFinal();
    }
}
