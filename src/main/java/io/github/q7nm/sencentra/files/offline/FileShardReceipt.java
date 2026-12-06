package io.github.q7nm.sencentra.files.offline;

import io.github.q7nm.sencentra.identity.NodeIdentity;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Objects;

public record FileShardReceipt(FileShardHeader header, byte[] recipientKey, byte[] signature) {

    private static final int MAGIC = 0x53535231;
    public static final int ENCODED_BYTES = Integer.BYTES + FileShardHeader.ENCODED_BYTES
            + FileShardHeader.KEY_BYTES + FileShardHeader.SIGNATURE_BYTES;

    public FileShardReceipt {
        Objects.requireNonNull(header);
        recipientKey = FileShardHeader.copy(recipientKey, FileShardHeader.KEY_BYTES);
        signature = FileShardHeader.copy(signature, FileShardHeader.SIGNATURE_BYTES);
    }

    @Override
    public byte[] recipientKey() {
        return recipientKey.clone();
    }

    @Override
    public byte[] signature() {
        return signature.clone();
    }

    public static FileShardReceipt create(NodeIdentity recipient, FileShardHeader importedHeader)
            throws GeneralSecurityException {
        importedHeader.verify();
        if (!recipient.nodeId().equals(importedHeader.destinationId())) {
            throw new GeneralSecurityException("Only file recipient may acknowledge shard");
        }
        var unsigned = new FileShardReceipt(importedHeader, recipient.keyPair().getPublic().getEncoded(),
                new byte[FileShardHeader.SIGNATURE_BYTES]);
        var receipt = new FileShardReceipt(importedHeader, unsigned.recipientKey,
                FileShardHeader.sign(recipient, unsigned.signedData()));
        receipt.verify();
        return receipt;
    }

    public void verify() throws GeneralSecurityException {
        header.verify();
        FileShardHeader.verifySignature(header.destinationId(), recipientKey, signedData(), signature);
    }

    public void verifyFor(FileShardHeader expected) throws GeneralSecurityException {
        verify();
        if (!MessageDigest.isEqual(header.encode(), expected.encode())) {
            throw new GeneralSecurityException("Receipt does not match expected shard");
        }
    }

    private byte[] signedData() {
        return ByteBuffer.allocate(ENCODED_BYTES - FileShardHeader.SIGNATURE_BYTES)
                .putInt(MAGIC).put(header.encode()).put(recipientKey).array();
    }

    public byte[] encode() {
        return ByteBuffer.allocate(ENCODED_BYTES).put(signedData()).put(signature).array();
    }

    public static FileShardReceipt decode(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length != ENCODED_BYTES)
            throw new IOException("Invalid shard receipt length");
        var buffer = ByteBuffer.wrap(encoded);
        if (buffer.getInt() != MAGIC)
            throw new IOException("Unknown shard receipt format");
        return new FileShardReceipt(FileShardHeader.decode(FileShardHeader.read(buffer, FileShardHeader.ENCODED_BYTES)),
                FileShardHeader.read(buffer, FileShardHeader.KEY_BYTES),
                FileShardHeader.read(buffer, FileShardHeader.SIGNATURE_BYTES));
    }
}
