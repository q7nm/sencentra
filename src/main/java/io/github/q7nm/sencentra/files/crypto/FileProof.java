package io.github.q7nm.sencentra.files.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class FileProof {

    private static final byte[] DOMAIN = "SENCENTRA-FILE-PROOF-V1".getBytes(StandardCharsets.US_ASCII);

    private FileProof() {
    }

    public static byte[] create(FileManifest manifest, byte[] key, boolean acknowledgement, int index)
            throws Exception {
        if (key == null || key.length != 32 || index < -1 || index >= manifest.chunkCount()
                || (!acknowledgement && index != -1))
            throw new IllegalArgumentException("Invalid proof context");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(ByteBuffer.allocate(DOMAIN.length + 32 + 1 + Integer.BYTES)
                .put(DOMAIN).put(manifest.digest()).put((byte) (acknowledgement ? 1 : 0))
                .putInt(index).array());
    }

    public static boolean verify(FileManifest manifest, byte[] key, boolean acknowledgement,
            int index, byte[] proof) throws Exception {
        return proof != null && MessageDigest.isEqual(create(manifest, key, acknowledgement, index), proof);
    }
}
