package io.github.q7nm.sencentra.protocol.payload.files;

import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.files.crypto.FileManifest;

public record FileChunkPayload(String transferId, long fileBytes, int index, byte[] ciphertext) {

    public FileChunkPayload {
        if (transferId == null || !CanonicalUuid.matchesParsed(transferId)
                || fileBytes <= 0 || fileBytes > FileManifest.MAX_FILE_BYTES
                || index < 0 || (long) index * FileManifest.CHUNK_BYTES >= fileBytes
                || ciphertext == null
                || ciphertext.length != Math.min(FileManifest.CHUNK_BYTES,
                        fileBytes - (long) index * FileManifest.CHUNK_BYTES) + FileManifest.CHUNK_OVERHEAD) {
            throw new IllegalArgumentException("Invalid file chunk");
        }
        ciphertext = ciphertext.clone();
    }

    @Override
    public byte[] ciphertext() {
        return ciphertext.clone();
    }
}
