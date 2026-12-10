package io.github.q7nm.sencentra.app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

final class IntegrationImages {

    private static final byte[] PNG = { (byte) 137, 80, 78, 71, 13, 10, 26, 10 };

    private IntegrationImages() {
    }

    static byte[] transparentPng(String metadata) throws IOException {
        int width = 2100, height = 100;
        var bytes = new ByteArrayOutputStream();
        try (var png = new DataOutputStream(bytes)) {
            png.write(PNG);
            write(png, "IHDR",
                    ByteBuffer.allocate(13).putInt(width).putInt(height).put((byte) 8).put((byte) 6).array());
            write(png, "tEXt", ("Comment\0" + metadata).getBytes(StandardCharsets.US_ASCII));
            byte[] row = new byte[1 + width * 4];
            for (int i = 1; i < row.length; i += 4) {
                row[i] = 40;
                row[i + 1] = 100;
                row[i + 2] = (byte) 200;
                row[i + 3] = (byte) 128;
            }
            var compressed = new ByteArrayOutputStream();
            try (var zip = new DeflaterOutputStream(compressed)) {
                for (int i = 0; i < height; i++)
                    zip.write(row);
            }
            write(png, "IDAT", compressed.toByteArray());
            write(png, "IEND", new byte[0]);
        }
        return bytes.toByteArray();
    }

    static void verifyCompressed(byte[] image, String metadata) {
        assertArrayEquals(PNG, Arrays.copyOf(image, PNG.length));
        var bytes = ByteBuffer.wrap(image);
        assertEquals(2048, bytes.getInt(16));
        assertEquals(98, bytes.getInt(20));
        assertEquals(6, bytes.get(25));
        assertFalse(new String(image, StandardCharsets.ISO_8859_1).contains(metadata));
    }

    private static void write(DataOutputStream png, String type, byte[] data) throws IOException {
        byte[] kind = type.getBytes(StandardCharsets.US_ASCII);
        var crc = new CRC32();
        crc.update(kind);
        crc.update(data);
        png.writeInt(data.length);
        png.write(kind);
        png.write(data);
        png.writeInt((int) crc.getValue());
    }
}
