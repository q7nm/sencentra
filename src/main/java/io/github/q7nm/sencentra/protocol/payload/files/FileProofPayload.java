package io.github.q7nm.sencentra.protocol.payload.files;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.files.crypto.FileManifest;

public record FileProofPayload(String transferId, long fileBytes, int index, byte[] proof) {

    public FileProofPayload {
        if (transferId == null || !CanonicalUuid.matchesParsed(transferId)
                || fileBytes < 0 || fileBytes > FileManifest.MAX_FILE_BYTES
                || index < -1 || index >= (fileBytes + FileManifest.CHUNK_BYTES - 1) / FileManifest.CHUNK_BYTES
                || proof == null || proof.length != 32) {
            throw new IllegalArgumentException("Invalid file proof");
        }
        proof = proof.clone();
    }

    @Override
    public byte[] proof() {
        return proof.clone();
    }
}
