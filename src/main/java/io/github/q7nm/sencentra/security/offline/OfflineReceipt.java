package io.github.q7nm.sencentra.security.offline;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.identity.NodeIdentity;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.HexFormat;

public record OfflineReceipt(String relayId, String reservationId, String messageId,
        String senderId, String recipientId, byte[] recipientKey, byte[] signature) {

    public OfflineReceipt {
        validateId(relayId);
        validateId(senderId);
        validateId(recipientId);
        validateUuid(reservationId);
        validateUuid(messageId);
        if (senderId.equals(recipientId) || recipientKey == null || recipientKey.length == 0
                || recipientKey.length > 256 || signature == null || signature.length != 64) {
            throw new IllegalArgumentException("Invalid offline receipt");
        }
        recipientKey = recipientKey.clone();
        signature = signature.clone();
    }

    @Override
    public byte[] recipientKey() {
        return recipientKey.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }

    public static OfflineReceipt create(NodeIdentity identity, String relayId,
            String reservationId, String messageId, String senderId)
            throws GeneralSecurityException, IOException {
        var unsigned = new OfflineReceipt(relayId, reservationId, messageId, senderId,
                identity.nodeId(), identity.keyPair().getPublic().getEncoded(), new byte[64]);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(identity.keyPair().getPrivate());
        signer.update(unsigned.signedData());
        return new OfflineReceipt(relayId, reservationId, messageId, senderId,
                identity.nodeId(), unsigned.recipientKey(), signer.sign());
    }

    public void verify() throws GeneralSecurityException, IOException {
        var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(recipientKey));
        if (!MessageDigest.isEqual(key.getEncoded(), recipientKey)
                || !recipientId.equals(HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(recipientKey)))) {
            throw new GeneralSecurityException("Receipt key does not match recipient");
        }
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(signedData());
        if (!verifier.verify(signature))
            throw new GeneralSecurityException("Invalid offline receipt signature");
    }

    public byte[] signedData() throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeUTF("SENCENTRA-OFFLINE-RECEIPT-V1");
            out.writeUTF(relayId);
            out.writeUTF(reservationId);
            out.writeUTF(messageId);
            out.writeUTF(senderId);
            out.writeUTF(recipientId);
            out.writeInt(recipientKey.length);
            out.write(recipientKey);
        }
        return buffer.toByteArray();
    }

    private static void validateId(String value) {
        if (value == null || !NodeIdentity.isCanonicalId(value)) {
            throw new IllegalArgumentException("Invalid receipt node ID");
        }
    }

    private static void validateUuid(String value) {
        if (value == null || !CanonicalUuid.matchesParsed(value)) {
            throw new IllegalArgumentException("Invalid receipt UUID");
        }
    }
}
