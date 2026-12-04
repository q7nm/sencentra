package io.github.q7nm.sencentra.network.discovery;

import io.github.q7nm.sencentra.identity.NodeIdentity;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.HexFormat;

final class LanBeacon {

    private static final String MAGIC = "SENCENTRA-LAN-V1";
    static final int MAX_BYTES = 512;
    static final long MAX_AGE_MILLIS = 90_000;

    static byte[] encode(NodeIdentity identity, int port)
            throws IOException, GeneralSecurityException {
        var buffer = new ByteArrayOutputStream();
        var out = new DataOutputStream(buffer);
        byte[] key = identity.keyPair().getPublic().getEncoded();
        out.writeUTF(MAGIC);
        out.writeLong(System.currentTimeMillis());
        out.writeShort(port);
        out.writeShort(key.length);
        out.write(key);
        out.flush();

        byte[] body = buffer.toByteArray();
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(identity.keyPair().getPrivate());
        signer.update(body);
        out.write(signer.sign());
        out.flush();
        return buffer.toByteArray();
    }

    static Advertisement decode(byte[] bytes, int length)
            throws IOException, GeneralSecurityException {
        if (length <= 64 || length > MAX_BYTES || length > bytes.length) {
            throw new IOException("Invalid LAN beacon size");
        }

        int bodyLength = length - 64;
        var in = new DataInputStream(new ByteArrayInputStream(bytes, 0, bodyLength));
        if (!MAGIC.equals(in.readUTF()))
            throw new IOException("Unknown LAN protocol");

        long timestamp = in.readLong();
        long now = System.currentTimeMillis();
        if (timestamp < now - MAX_AGE_MILLIS || timestamp > now + MAX_AGE_MILLIS) {
            throw new IOException("Expired LAN beacon");
        }

        int port = in.readUnsignedShort();
        int keyLength = in.readUnsignedShort();
        if (port == 0 || keyLength < 1 || keyLength > 256 || keyLength != in.available()) {
            throw new IOException("Invalid LAN beacon fields");
        }

        byte[] key = in.readNBytes(keyLength);
        var publicKey = KeyFactory.getInstance("Ed25519")
                .generatePublic(new X509EncodedKeySpec(key));
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(publicKey);
        verifier.update(bytes, 0, bodyLength);
        if (!verifier.verify(bytes, bodyLength, 64)) {
            throw new GeneralSecurityException("Invalid LAN beacon signature");
        }

        String nodeId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key));
        return new Advertisement(nodeId, port, timestamp);
    }

    record Advertisement(String nodeId, int port, long timestamp) {
    }

    private LanBeacon() {
    }
}
