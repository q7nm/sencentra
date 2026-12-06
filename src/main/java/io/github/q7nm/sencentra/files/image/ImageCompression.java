package io.github.q7nm.sencentra.files.image;

import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.CRC32;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import io.github.q7nm.sencentra.config.ProfileLimits;

public final class ImageCompression {

    public enum Mode {

        ORIGINAL, COMPRESSED
    }

    public static final int MAX_INPUT_BYTES = 32 * 1024 * 1024;
    public static final int MAX_PIXELS = 16_000_000;
    public static final int MAX_DIMENSION = 16_384;
    private static final int MAX_AVATAR_INPUT_BYTES = 64 * 1024 * 1024;
    private static final long MAX_AVATAR_INPUT_PIXELS = 100_000_000L;
    private static final int MAX_AVATAR_INPUT_DIMENSION = 32_768;
    public static final int MAX_EDGE = 2048;
    public static final float JPEG_QUALITY = 0.80f;
    private static final float AVATAR_JPEG_QUALITY = 0.92f;

    public record Result(byte[] bytes, String fileName, String mediaType, int width, int height)
            implements AutoCloseable {

        @Override
        public void close() {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private record Format(String name, int orientation) {
    }

    private ImageCompression() {
    }

    public static Result compress(Path source) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) > MAX_INPUT_BYTES)
            throw new IOException("Image must be a regular file of at most 32 MiB");
        byte[] input;
        try (var stream = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
            input = stream.readNBytes(MAX_INPUT_BYTES + 1);
        }
        try {
            return compress(input, source.getFileName().toString());
        } finally {
            Arrays.fill(input, (byte) 0);
        }
    }

    public static Result compress(byte[] input, String fileName) throws IOException {
        if (input == null || input.length == 0 || input.length > MAX_INPUT_BYTES)
            throw new IOException("Image exceeds input limit");
        Format format = inspect(input);
        BufferedImage decoded = decode(input, format.name());
        try {
            BufferedImage scaled = scale(decoded);
            try {
                BufferedImage oriented = orient(scaled, format.orientation());
                try {
                    boolean alpha = oriented.getColorModel().hasAlpha();
                    String extension = alpha ? "png" : "jpg";
                    byte[] bytes = encode(oriented, alpha);
                    return new Result(bytes, outputName(fileName, extension),
                            alpha ? "image/png" : "image/jpeg", oriented.getWidth(), oriented.getHeight());
                } finally {
                    if (oriented != scaled)
                        oriented.flush();
                }
            } finally {
                scaled.flush();
            }
        } finally {
            decoded.flush();
        }
    }

    public static byte[] preview(byte[] input) throws IOException {
        return preview(input, 768);
    }

    public static byte[] preview(byte[] input, int maxEdge) throws IOException {
        if (maxEdge < 32 || maxEdge > MAX_EDGE)
            throw new IOException("Invalid preview size");
        if (input == null || input.length == 0 || input.length > MAX_INPUT_BYTES)
            throw new IOException("Image exceeds preview limit");
        Format format = inspect(input);
        BufferedImage decoded = decode(input, format.name());
        try {
            BufferedImage scaled = scale(decoded, maxEdge);
            try {
                BufferedImage oriented = orient(scaled, format.orientation());
                try {
                    return encode(oriented, oriented.getColorModel().hasAlpha());
                } finally {
                    if (oriented != scaled)
                        oriented.flush();
                }
            } finally {
                if (scaled != decoded)
                    scaled.flush();
            }
        } finally {
            decoded.flush();
        }
    }

    public static byte[] profileAvatar(Path source) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) > MAX_AVATAR_INPUT_BYTES)
            throw new IOException("Choose a regular PNG, JPEG or SVG file of at most 64 MiB.");
        byte[] input;
        try (var stream = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
            input = stream.readNBytes(MAX_AVATAR_INPUT_BYTES + 1);
        }
        try {
            if (input.length == 0 || input.length > MAX_AVATAR_INPUT_BYTES)
                throw new IOException("Avatar exceeds input limit");
            boolean raster = isRaster(input);
            Format format = raster ? inspect(input, true) : new Format("svg", 1);
            BufferedImage decoded = raster ? decode(input, format.name(), true) : SvgAvatarRenderer.render(input);
            try {
                for (int edge : new int[] { ProfileLimits.MAX_AVATAR_EDGE, 448, 384, 320, 256, 224, 192, 160, 128, 96,
                        64, 32 }) {
                    BufferedImage scaled = scale(decoded, edge);
                    try {
                        BufferedImage oriented = orient(scaled, format.orientation());
                        try {
                            byte[] result = encode(oriented, oriented.getColorModel().hasAlpha(), AVATAR_JPEG_QUALITY);
                            if (result.length <= ProfileLimits.MAX_AVATAR_BYTES)
                                return result;
                            Arrays.fill(result, (byte) 0);
                        } finally {
                            if (oriented != scaled)
                                oriented.flush();
                        }
                    } finally {
                        scaled.flush();
                    }
                }
                throw new IOException("Avatar exceeds output limit");
            } finally {
                decoded.flush();
            }
        } finally {
            Arrays.fill(input, (byte) 0);
        }
    }

    public static void validateProfileAvatar(byte[] data) throws IOException {
        if (data == null || data.length == 0 || data.length > ProfileLimits.MAX_AVATAR_BYTES)
            throw new IOException("Invalid avatar size");
        Format format = inspect(data);
        if (format.orientation() != 1)
            throw new IOException("Avatar must have normalized orientation");
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            var readers = ImageIO.getImageReadersByFormatName(format.name());
            if (!readers.hasNext())
                throw new IOException("Avatar decoder unavailable");
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > ProfileLimits.MAX_AVATAR_EDGE
                        || height > ProfileLimits.MAX_AVATAR_EDGE)
                    throw new IOException("Avatar dimensions exceed limits");
            } finally {
                reader.dispose();
            }
        }
        BufferedImage decoded = decode(data, format.name());
        decoded.flush();
    }

    private static boolean isRaster(byte[] data) {
        return data.length >= 8
                && Arrays.equals(data, 0, 8, new byte[] { (byte) 137, 80, 78, 71, 13, 10, 26, 10 }, 0, 8)
                || data.length >= 2 && u8(data, 0) == 255 && u8(data, 1) == 216;
    }

    private static Format inspect(byte[] data) throws IOException {
        return inspect(data, false);
    }

    private static Format inspect(byte[] data, boolean avatarImport) throws IOException {
        if (data.length >= 8 && Arrays.equals(data, 0, 8, new byte[] { (byte) 137, 80, 78, 71, 13, 10, 26, 10 }, 0, 8))
            return new Format("png", pngOrientation(data, avatarImport));
        if (data.length >= 4 && u8(data, 0) == 255 && u8(data, 1) == 216)
            return new Format("jpeg", jpegOrientation(data));
        throw new IOException("Compression supports static JPEG and PNG only; use original mode");
    }

    private static int pngOrientation(byte[] data, boolean avatarImport) throws IOException {
        var buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        int pos = 8, orientation = 1;
        boolean exif = false, end = false, first = true, imageData = false;
        while (pos <= data.length - 12) {
            long length = Integer.toUnsignedLong(buffer.getInt(pos));
            if (length > data.length - pos - 12L)
                throw new IOException("Invalid PNG chunk length");
            int count = (int) length, type = buffer.getInt(pos + 4), offset = pos + 8;
            var crc = new CRC32();
            crc.update(data, pos + 4, count + 4);
            if (crc.getValue() != Integer.toUnsignedLong(buffer.getInt(offset + count)))
                throw new IOException("Invalid PNG checksum");
            if (first) {
                if (type != 0x49484452 || count != 13)
                    throw new IOException("Invalid PNG header");
                validateDimensions(buffer.getInt(offset), buffer.getInt(offset + 4), avatarImport);
                first = false;
            } else if (type == 0x49484452)
                throw new IOException("Duplicate PNG header");
            if (type == 0x6163544c || type == 0x6663544c || type == 0x66644154)
                throw new IOException("Animated PNG must be sent in original mode");
            if (type == 0x65484966) {
                if (exif)
                    throw new IOException("Duplicate PNG orientation metadata");
                orientation = tiffOrientation(data, offset, count);
                exif = true;
            }
            if (type == 0x49444154)
                imageData = true;
            pos = offset + count + 4;
            if (type == 0x49454e44) {
                if (count != 0 || pos != data.length || !imageData)
                    throw new IOException("Invalid PNG ending");
                end = true;
                break;
            }
        }
        if (!end)
            throw new IOException("Incomplete PNG");
        return orientation;
    }

    private static int jpegOrientation(byte[] data) throws IOException {
        int pos = 2, orientation = 1;
        boolean exif = false, scan = false, seenScan = false;
        while (pos < data.length) {
            if (scan) {
                while (pos < data.length && u8(data, pos) != 255)
                    pos++;
                if (pos == data.length)
                    break;
            }
            if (u8(data, pos++) != 255)
                throw new IOException("Invalid JPEG marker");
            while (pos < data.length && u8(data, pos) == 255)
                pos++;
            if (pos >= data.length)
                throw new IOException("Truncated JPEG marker");
            int marker = u8(data, pos++);
            if (scan && (marker == 0 || marker >= 208 && marker <= 215))
                continue;
            scan = false;
            if (marker == 217) {
                if (!seenScan || pos != data.length)
                    throw new IOException("Invalid JPEG ending");
                return orientation;
            }
            if (marker == 216 || marker == 0 || marker == 1 || marker >= 208 && marker <= 215)
                throw new IOException("Invalid JPEG header marker");
            if (pos > data.length - 2)
                throw new IOException("Truncated JPEG segment");
            int length = (u8(data, pos) << 8) | u8(data, pos + 1);
            if (length < 2 || length > data.length - pos)
                throw new IOException("Invalid JPEG segment length");
            if (marker == 225 && length >= 8 && data[pos + 2] == 'E' && data[pos + 3] == 'x'
                    && data[pos + 4] == 'i' && data[pos + 5] == 'f' && data[pos + 6] == 0 && data[pos + 7] == 0) {
                if (exif)
                    throw new IOException("Duplicate JPEG orientation metadata");
                orientation = tiffOrientation(data, pos + 8, length - 8);
                exif = true;
            }
            if (marker == 226 && length >= 6 && data[pos + 2] == 'M' && data[pos + 3] == 'P'
                    && data[pos + 4] == 'F' && data[pos + 5] == 0)
                throw new IOException("Multi-picture JPEG must be sent in original mode");
            pos += length;
            if (marker == 218) {
                scan = true;
                seenScan = true;
            }
        }
        throw new IOException("Incomplete JPEG");
    }

    private static int tiffOrientation(byte[] data, int offset, int length) throws IOException {
        if (length < 8)
            throw new IOException("Invalid EXIF header");
        var tiff = ByteBuffer.wrap(data, offset, length).slice();
        int order = Short.toUnsignedInt(tiff.getShort(0));
        if (order == 0x4949)
            tiff.order(ByteOrder.LITTLE_ENDIAN);
        else if (order == 0x4d4d)
            tiff.order(ByteOrder.BIG_ENDIAN);
        else
            throw new IOException("Invalid EXIF byte order");
        if (Short.toUnsignedInt(tiff.getShort(2)) != 42)
            throw new IOException("Invalid EXIF format");
        long ifd = Integer.toUnsignedLong(tiff.getInt(4));
        if (ifd < 8 || ifd > length - 2L)
            throw new IOException("Invalid EXIF directory");
        int entries = Short.toUnsignedInt(tiff.getShort((int) ifd));
        if (ifd + 2L + 12L * entries + 4 > length)
            throw new IOException("Truncated EXIF directory");
        int orientation = 1;
        boolean found = false;
        for (int i = 0; i < entries; i++) {
            int at = (int) ifd + 2 + 12 * i;
            if (Short.toUnsignedInt(tiff.getShort(at)) != 274)
                continue;
            if (found || Short.toUnsignedInt(tiff.getShort(at + 2)) != 3 || tiff.getInt(at + 4) != 1)
                throw new IOException("Invalid EXIF orientation");
            orientation = Short.toUnsignedInt(tiff.getShort(at + 8));
            if (orientation < 1 || orientation > 8)
                throw new IOException("Invalid EXIF orientation value");
            found = true;
        }
        return orientation;
    }

    private static int u8(byte[] data, int index) {
        return Byte.toUnsignedInt(data[index]);
    }

    private static void validateDimensions(int width, int height, boolean avatarImport) throws IOException {
        int edge = avatarImport ? MAX_AVATAR_INPUT_DIMENSION : MAX_DIMENSION;
        long pixels = avatarImport ? MAX_AVATAR_INPUT_PIXELS : MAX_PIXELS;
        if (width <= 0 || height <= 0 || width > edge || height > edge || (long) width * height > pixels)
            throw new IOException("Image dimensions exceed compression limits");
    }

    private static BufferedImage decode(byte[] input, String format) throws IOException {
        return decode(input, format, false);
    }

    private static BufferedImage decode(byte[] input, String format, boolean avatarImport) throws IOException {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(input))) {
            var readers = ImageIO.getImageReadersByFormatName(format);
            if (!readers.hasNext())
                throw new IOException("Image decoder unavailable");
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                validateDimensions(width, height, avatarImport);
                boolean[] warning = { false };
                reader.addIIOReadWarningListener((source, message) -> warning[0] = true);
                ImageReadParam param = reader.getDefaultReadParam();
                int step = avatarImport ? Math.max(1, (Math.max(width, height) + 1023) / 1024) : 1;
                if (step > 1)
                    param.setSourceSubsampling(step, step, 0, 0);
                BufferedImage image = reader.read(0, param);
                if (image == null || warning[0] || image.getWidth() != (width + step - 1) / step
                        || image.getHeight() != (height + step - 1) / step) {
                    if (image != null)
                        image.flush();
                    throw new IOException("Invalid or incomplete image");
                }
                return image;
            } finally {
                reader.dispose();
            }
        }
    }

    private static BufferedImage scale(BufferedImage source) {
        return scale(source, MAX_EDGE);
    }

    private static BufferedImage scale(BufferedImage source, int maxEdge) {
        int width = source.getWidth(), height = source.getHeight();
        double ratio = Math.min(1.0, maxEdge / (double) Math.max(width, height));
        int w = Math.max(1, (int) Math.round(width * ratio)), h = Math.max(1, (int) Math.round(height * ratio));
        var target = new BufferedImage(w, h, source.getColorModel().hasAlpha()
                ? BufferedImage.TYPE_INT_ARGB
                : BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setComposite(AlphaComposite.Src);
            graphics.drawImage(source, 0, 0, w, h, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    private static BufferedImage orient(BufferedImage source, int orientation) {
        if (orientation == 1)
            return source;
        int w = source.getWidth(), h = source.getHeight();
        var result = new BufferedImage(orientation >= 5 ? h : w, orientation >= 5 ? w : h, source.getType());
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int dx = switch (orientation) {
                    case 2, 3 -> w - 1 - x;
                    case 5, 8 -> y;
                    case 6, 7 -> h - 1 - y;
                    default -> x;
                };
                int dy = switch (orientation) {
                    case 3, 4 -> h - 1 - y;
                    case 5, 6 -> x;
                    case 7, 8 -> w - 1 - x;
                    default -> y;
                };
                result.setRGB(dx, dy, source.getRGB(x, y));
            }
        return result;
    }

    private static byte[] encode(BufferedImage image, boolean alpha) throws IOException {
        return encode(image, alpha, JPEG_QUALITY);
    }

    private static byte[] encode(BufferedImage image, boolean alpha, float jpegQuality) throws IOException {
        var writers = ImageIO.getImageWritersByFormatName(alpha ? "png" : "jpeg");
        if (!writers.hasNext())
            throw new IOException("Image encoder unavailable");
        var writer = writers.next();
        var bytes = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(output);
            var param = writer.getDefaultWriteParam();
            if (!alpha) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(jpegQuality);
            }
            writer.write(null, new IIOImage(image, null, null), param);
            output.flush();
        } finally {
            writer.dispose();
        }
        if (bytes.size() == 0 || bytes.size() > MAX_INPUT_BYTES)
            throw new IOException("Encoded image exceeds output limit");
        return bytes.toByteArray();
    }

    private static String outputName(String original, String extension) {
        int dot = original.lastIndexOf('.');
        String stem = dot > 0 ? original.substring(0, dot) : original;
        String suffix = "-compressed." + extension;
        int remaining = 255 - suffix.length();
        var name = new StringBuilder();
        for (int i = 0; i < stem.length();) {
            int code = stem.codePointAt(i);
            String part = new String(Character.toChars(code));
            int length = part.getBytes(StandardCharsets.UTF_8).length;
            if (length > remaining)
                break;
            name.append(part);
            remaining -= length;
            i += Character.charCount(code);
        }
        return (name.isEmpty() ? "image" : name.toString()) + suffix;
    }
}
