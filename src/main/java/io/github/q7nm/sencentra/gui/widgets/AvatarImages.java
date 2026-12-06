package io.github.q7nm.sencentra.gui.widgets;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Locale;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import io.github.q7nm.sencentra.files.image.ImageCompression;

public final class AvatarImages {

    private static final int SIZE = 128;
    private static final int[] COLORS = { 0x316ca1, 0x7856a6, 0x23776b, 0xa44c66, 0x946025, 0x476c89, 0x536e36 };

    private AvatarImages() {
    }

    public static String initial(String name) {
        if (name == null || name.isBlank())
            return "?";
        int point = name.strip().codePointAt(0);
        if (!Character.isLetterOrDigit(point))
            return "?";
        return new String(Character.toChars(point)).toUpperCase(Locale.ROOT);
    }

    public static byte[] render(byte[] source, String name, String identity) throws IOException {
        return render(source, name, identity, SIZE);
    }

    public static byte[] render(byte[] source, String name, String identity, int size) throws IOException {
        if (size < 16 || size > SIZE)
            throw new IllegalArgumentException("Invalid avatar size");
        BufferedImage photo = null;
        if (source != null) {
            try {
                ImageCompression.validateProfileAvatar(source);
                try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
                    var readers = ImageIO.getImageReaders(input);
                    if (readers.hasNext()) {
                        var reader = readers.next();
                        try {
                            reader.setInput(input, true, true);
                            photo = reader.read(0);
                        } finally {
                            reader.dispose();
                        }
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                if (photo != null)
                    photo.flush();
                photo = null;
            }
        }
        var image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        var mask = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        try {
            Graphics2D g = image.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.setColor(new Color(COLORS[Math.floorMod(identity == null ? 0 : identity.hashCode(), COLORS.length)]));
                g.fillRect(0, 0, size, size);
                if (photo != null) {
                    int side = Math.min(photo.getWidth(), photo.getHeight());
                    int x = (photo.getWidth() - side) / 2, y = (photo.getHeight() - side) / 2;
                    g.drawImage(photo, 0, 0, size, size, x, y, x + side, y + side, null);
                } else {
                    String letter = initial(name);
                    g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, Math.max(8, 62 * size / SIZE)));
                    g.setColor(Color.WHITE);
                    var metrics = g.getFontMetrics();
                    g.drawString(letter, (size - metrics.stringWidth(letter)) / 2,
                            (size - metrics.getHeight()) / 2 + metrics.getAscent());
                }
                Graphics2D mg = mask.createGraphics();
                try {
                    mg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    mg.setColor(Color.WHITE);
                    mg.fill(new Ellipse2D.Double(0, 0, size, size));
                } finally {
                    mg.dispose();
                }
                g.setComposite(AlphaComposite.DstIn);
                g.drawImage(mask, 0, 0, null);
            } finally {
                g.dispose();
            }
            var output = new ByteArrayOutputStream();
            try (var stream = new MemoryCacheImageOutputStream(output)) {
                if (!ImageIO.write(image, "png", stream))
                    throw new IOException("PNG encoder unavailable");
            }
            return output.toByteArray();
        } finally {
            image.flush();
            mask.flush();
            if (photo != null)
                photo.flush();
        }
    }
}
