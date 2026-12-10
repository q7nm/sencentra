package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.image.ImageCompression;

@Tag("component")
@Tag("file-images")
@Timeout(180)
final class ImageCompressionTest {

    @Test
    void validatesBoundsOrientationAndTransparency(@TempDir Path dir) throws Exception {
        try {
            var photo = new BufferedImage(3000, 1500, BufferedImage.TYPE_INT_RGB);
            var graphics = photo.createGraphics();
            try {
                graphics.setColor(Color.RED);
                graphics.fillRect(0, 0, 1500, 1500);
                graphics.setColor(Color.BLUE);
                graphics.fillRect(1500, 0, 1500, 1500);
            } finally {
                graphics.dispose();
            }
            Path jpeg = dir.resolve("photo.jpg");
            assertTrue(ImageIO.write(photo, "jpeg", jpeg.toFile()), "JPEG fixture writer");
            photo.flush();
            byte[] original = Files.readAllBytes(jpeg);
            try (var result = ImageCompression.compress(jpeg)) {
                assertTrue(result.width() == 2048 && result.height() == 1024, "proportional scale");
                assertTrue(result.mediaType().equals("image/jpeg") && result.fileName().equals("photo-compressed.jpg"),
                        "JPEG metadata");
                var image = ImageIO.read(new ByteArrayInputStream(result.bytes()));
                assertTrue(image.getWidth() == 2048 && image.getHeight() == 1024, "JPEG output dimensions");
                image.flush();
            }
            assertTrue(Arrays.equals(original, Files.readAllBytes(jpeg)), "original changed");

            byte[] tiff = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 0x4949)
                    .putShort((short) 42).putInt(8).putShort((short) 1).putShort((short) 274).putShort((short) 3)
                    .putInt(1).putShort((short) 6).putShort((short) 0).putInt(0).array();
            var orientedBytes = new ByteArrayOutputStream();
            orientedBytes.write(original, 0, 2);
            orientedBytes.write(new byte[] { (byte) 255, (byte) 225, 0, 34, 'E', 'x', 'i', 'f', 0, 0 });
            orientedBytes.write(tiff);
            orientedBytes.write(original, 2, original.length - 2);
            Path rotated = dir.resolve("rotated.jpg");
            Files.write(rotated, orientedBytes.toByteArray());
            try (var result = ImageCompression.compress(rotated)) {
                assertTrue(result.width() == 1024 && result.height() == 2048, "EXIF rotation dimensions");
                var image = ImageIO.read(new ByteArrayInputStream(result.bytes()));
                int top = image.getRGB(512, 200), bottom = image.getRGB(512, 1800);
                assertTrue(((top >>> 16) & 255) > (top & 255) && (bottom & 255) > ((bottom >>> 16) & 255),
                        "orientation pixels");
                image.flush();
                assertTrue(!contains(result.bytes(), new byte[] { 'E', 'x', 'i', 'f', 0, 0 }), "EXIF copied");
            }

            var alpha = new BufferedImage(80, 40, BufferedImage.TYPE_INT_ARGB);
            alpha.setRGB(20, 10, 0x8066cc33);
            Path png = dir.resolve("transparent.png");
            assertTrue(ImageIO.write(alpha, "png", png.toFile()), "PNG fixture writer");
            alpha.flush();
            byte[] pngBytes = Files.readAllBytes(png);
            try (var result = ImageCompression.compress(png)) {
                assertTrue(result.width() == 80 && result.height() == 40 && result.mediaType().equals("image/png"),
                        "PNG geometry/format");
                var decoded = ImageIO.read(new ByteArrayInputStream(result.bytes()));
                assertTrue((decoded.getRGB(20, 10) >>> 24) == 128 && (decoded.getRGB(0, 0) >>> 24) == 0, "alpha lost");
                decoded.flush();
                byte[] owned = result.bytes();
                result.close();
                assertTrue(owned[0] == 0 && owned[1] == 0, "result buffer not cleared");
            }
            byte[] orientedPng = insertChunk(pngBytes, 0x65484966, tiff);
            Path rotatedPng = dir.resolve("rotated.png");
            Files.write(rotatedPng, orientedPng);
            try (var result = ImageCompression.compress(rotatedPng)) {
                var decoded = ImageIO.read(new ByteArrayInputStream(result.bytes()));
                assertTrue(result.width() == 40 && result.height() == 80 && (decoded.getRGB(29, 20) >>> 24) == 128,
                        "PNG EXIF orientation");
                decoded.flush();
            }
            Path animated = dir.resolve("animated.png");
            Files.write(animated,
                    insertChunk(pngBytes, 0x6163544c, ByteBuffer.allocate(8).putInt(2).putInt(0).array()));
            reject(animated);
            Path oversized = dir.resolve("large.png");
            byte[] invalid = pngBytes.clone();
            ByteBuffer.wrap(invalid).putInt(16, 5000).putInt(20, 5000);
            CRC32 crc = new CRC32();
            crc.update(invalid, 12, 17);
            ByteBuffer.wrap(invalid).putInt(29, (int) crc.getValue());
            Files.write(oversized, invalid);
            reject(oversized);
            Path huge = dir.resolve("too-big.jpg");
            try (var channel = FileChannel.open(huge, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                channel.position(ImageCompression.MAX_INPUT_BYTES);
                channel.write(ByteBuffer.wrap(new byte[] { 1 }));
            }
            reject(huge);
            Path corrupt = dir.resolve("corrupt.png");
            invalid = pngBytes.clone();
            invalid[29] ^= 1;
            Files.write(corrupt, invalid);
            reject(corrupt);
            Path truncated = dir.resolve("truncated.jpg");
            Files.write(truncated, Arrays.copyOf(original, original.length - 2));
            reject(truncated);
            Path multiple = dir.resolve("multiple.jpg");
            var concatenated = new ByteArrayOutputStream();
            concatenated.write(original);
            concatenated.write(original);
            Files.write(multiple, concatenated.toByteArray());
            reject(multiple);
            Path unsupported = dir.resolve("fake.jpg");
            Files.writeString(unsupported, "<svg/>");
            reject(unsupported);
            assertTrue(Arrays.equals(pngBytes, Files.readAllBytes(png)), "PNG source changed");
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
    }

    private static byte[] insertChunk(byte[] png, int type, byte[] content) throws IOException {
        var chunk = ByteBuffer.allocate(12 + content.length).putInt(content.length).putInt(type).put(content);
        CRC32 crc = new CRC32();
        crc.update(chunk.array(), 4, 4 + content.length);
        chunk.putInt((int) crc.getValue());
        var output = new ByteArrayOutputStream();
        output.write(png, 0, 33);
        output.write(chunk.array());
        output.write(png, 33, png.length - 33);
        return output.toByteArray();
    }

    private static boolean contains(byte[] data, byte[] target) {
        for (int i = 0; i <= data.length - target.length; i++)
            if (Arrays.equals(data, i, i + target.length, target, 0, target.length))
                return true;
        return false;
    }

    private static void reject(Path path) throws Exception {
        try (var _ = ImageCompression.compress(path)) {
            throw new AssertionError("Invalid image accepted: " + path.getFileName());
        } catch (IOException expected) {
        }
    }
}
