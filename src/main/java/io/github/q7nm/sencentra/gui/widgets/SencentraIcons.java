package io.github.q7nm.sencentra.gui.widgets;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import org.gnome.gdk.Texture;
import org.gnome.gtk.Image;

public final class SencentraIcons {

    public enum Kind {

        APPEARANCE, NETWORK, PRIVACY, BELL, RELAY, STORAGE, BACKUP, SECURITY, CHAT, CONTACTS, ARCHIVE, PLUS, SEARCH,
        SETTINGS, LOGOUT, LEFT, RIGHT, PIN, DOWN, REPLY, COPY, EDIT, FORWARD, RETRY, TRASH, CHECK, CLOSE, PLAY, PAUSE,
        DOWNLOAD, IMAGE, CLOCK, SENT, DELIVERED, READ, DELIVERY_ERROR, PAPERCLIP, SEND, SAVE_EDIT, DOCUMENT,
        CONNECTION_DIRECT, CONNECTION_RELAYED
    }

    private static final Map<Kind, Texture> CACHE = new HashMap<>();

    private SencentraIcons() {
    }

    public static Image create(Kind kind) {
        return create(kind, 18);
    }

    public static Image create(Kind kind, int size) {
        Texture texture = CACHE.get(kind);
        if (texture == null) {
            try {
                texture = Texture.fromBytes(render(kind));
                CACHE.put(kind, texture);
            } catch (Exception error) {
                throw new IllegalStateException("Cannot create bundled icon", error);
            }
        }
        Image icon = Image.fromPaintable(texture);
        icon.setPixelSize(size);
        icon.setSizeRequest(size, size);
        return icon;
    }

    private static byte[] render(Kind kind) throws IOException {
        var image = new BufferedImage(36, 36, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.scale(1.5, 1.5);
            g.setColor(new Color(kind == Kind.READ ? 0x398de5
                    : kind == Kind.DELIVERY_ERROR ? 0xd34b4b
                            : kind == Kind.SEND || kind == Kind.SAVE_EDIT ? 0xffffff : 0x858c97));
            g.setStroke(new BasicStroke(1.9f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            switch (kind) {
                case APPEARANCE -> {
                    g.draw(new Ellipse2D.Double(7, 7, 10, 10));
                    line(g, 12, 2, 12, 4);
                    line(g, 12, 20, 12, 22);
                    line(g, 2, 12, 4, 12);
                    line(g, 20, 12, 22, 12);
                    line(g, 5, 5, 6, 6);
                    line(g, 18, 18, 19, 19);
                    line(g, 5, 19, 6, 18);
                    line(g, 18, 6, 19, 5);
                }
                case NETWORK -> {
                    round(g, 3, 3, 18, 12, 2);
                    line(g, 12, 15, 12, 20);
                    line(g, 7, 20, 17, 20);
                }
                case PRIVACY -> {
                    round(g, 5, 10, 14, 11, 2);
                    var p = new Path2D.Double();
                    p.moveTo(8, 10);
                    p.lineTo(8, 7);
                    p.curveTo(8, 2, 16, 2, 16, 7);
                    p.lineTo(16, 10);
                    g.draw(p);
                    line(g, 12, 14, 12, 17);
                }
                case BELL -> {
                    var p = new Path2D.Double();
                    p.moveTo(4, 17);
                    p.curveTo(7, 14, 6, 12, 6, 9);
                    p.curveTo(6, 1, 18, 1, 18, 9);
                    p.curveTo(18, 12, 17, 14, 20, 17);
                    p.closePath();
                    g.draw(p);
                    p.reset();
                    p.moveTo(10, 20);
                    p.quadTo(12, 23, 14, 20);
                    g.draw(p);
                }
                case RELAY -> {
                    line(g, 3, 7, 21, 7);
                    line(g, 17, 3, 21, 7);
                    line(g, 17, 11, 21, 7);
                    line(g, 21, 17, 3, 17);
                    line(g, 7, 13, 3, 17);
                    line(g, 7, 21, 3, 17);
                }
                case STORAGE -> {
                    round(g, 3, 4, 18, 16, 3);
                    line(g, 3, 13, 21, 13);
                    g.fill(new Ellipse2D.Double(6, 15.5, 2.5, 2.5));
                    line(g, 12, 17, 17, 17);
                }
                case BACKUP -> {
                    round(g, 3, 7, 18, 13, 2);
                    round(g, 2, 3, 20, 4, 1);
                    line(g, 9, 11, 15, 11);
                    line(g, 12, 11, 12, 16);
                }
                case CHAT -> {
                    var p = new Path2D.Double();
                    p.moveTo(5, 4);
                    p.lineTo(19, 4);
                    p.quadTo(21, 4, 21, 6);
                    p.lineTo(21, 16);
                    p.quadTo(21, 18, 19, 18);
                    p.lineTo(9, 18);
                    p.lineTo(3, 22);
                    p.lineTo(3, 6);
                    p.quadTo(3, 4, 5, 4);
                    g.draw(p);
                    line(g, 7, 9, 17, 9);
                    line(g, 7, 13, 14, 13);
                }
                case CONTACTS -> {
                    g.draw(new Ellipse2D.Double(8, 3, 8, 8));
                    var p = new Path2D.Double();
                    p.moveTo(4, 21);
                    p.lineTo(4, 18);
                    p.quadTo(12, 9, 20, 18);
                    p.lineTo(20, 21);
                    g.draw(p);
                }
                case ARCHIVE -> {
                    round(g, 3, 7, 18, 14, 2);
                    round(g, 2, 3, 20, 4, 1);
                    line(g, 9, 12, 15, 12);
                }
                case PLUS -> {
                    line(g, 12, 4, 12, 20);
                    line(g, 4, 12, 20, 12);
                }
                case SEARCH -> {
                    g.draw(new Ellipse2D.Double(3, 3, 13, 13));
                    line(g, 15, 15, 21, 21);
                }
                case SETTINGS -> {
                    g.draw(new Ellipse2D.Double(5, 5, 14, 14));
                    g.draw(new Ellipse2D.Double(9, 9, 6, 6));
                    for (int i = 0; i < 8; i++) {
                        double a = i * Math.PI / 4;
                        line(g, (int) Math.round(12 + 7 * Math.cos(a)), (int) Math.round(12 + 7 * Math.sin(a)),
                                (int) Math.round(12 + 10 * Math.cos(a)), (int) Math.round(12 + 10 * Math.sin(a)));
                    }
                }
                case LOGOUT -> {
                    line(g, 11, 3, 4, 3);
                    line(g, 4, 3, 4, 21);
                    line(g, 4, 21, 11, 21);
                    line(g, 10, 12, 21, 12);
                    line(g, 17, 8, 21, 12);
                    line(g, 17, 16, 21, 12);
                }
                case LEFT -> {
                    line(g, 15, 5, 8, 12);
                    line(g, 8, 12, 15, 19);
                }
                case RIGHT -> {
                    line(g, 9, 5, 16, 12);
                    line(g, 16, 12, 9, 19);
                }
                case PIN -> {
                    var before = g.getTransform();
                    g.rotate(Math.PI / 4, 12, 12);
                    var p = new Path2D.Double();
                    p.moveTo(7, 3);
                    p.lineTo(17, 3);
                    p.lineTo(15, 6);
                    p.lineTo(15, 10);
                    p.lineTo(18, 13);
                    p.lineTo(18, 15);
                    p.lineTo(6, 15);
                    p.lineTo(6, 13);
                    p.lineTo(9, 10);
                    p.lineTo(9, 6);
                    p.closePath();
                    g.draw(p);
                    line(g, 12, 15, 12, 22);
                    g.setTransform(before);
                }
                case DOWN -> {
                    line(g, 5, 9, 12, 16);
                    line(g, 12, 16, 19, 9);
                }
                case REPLY -> {
                    line(g, 3, 10, 10, 3);
                    line(g, 3, 10, 10, 17);
                    var p = new Path2D.Double();
                    p.moveTo(3, 10);
                    p.lineTo(13, 10);
                    p.quadTo(21, 10, 21, 20);
                    g.draw(p);
                }
                case COPY -> {
                    round(g, 8, 7, 13, 14, 2);
                    line(g, 4, 17, 4, 4);
                    line(g, 4, 4, 17, 4);
                }
                case EDIT -> {
                    line(g, 4, 20, 5, 14);
                    line(g, 5, 14, 16, 3);
                    line(g, 16, 3, 21, 8);
                    line(g, 21, 8, 10, 19);
                    line(g, 10, 19, 4, 20);
                    line(g, 13, 6, 18, 11);
                }
                case FORWARD -> {
                    line(g, 21, 10, 14, 3);
                    line(g, 21, 10, 14, 17);
                    var p = new Path2D.Double();
                    p.moveTo(21, 10);
                    p.lineTo(11, 10);
                    p.quadTo(3, 10, 3, 20);
                    g.draw(p);
                }
                case RETRY -> {
                    g.drawArc(4, 4, 16, 16, 35, 285);
                    line(g, 20, 3, 20, 10);
                    line(g, 20, 10, 13, 10);
                }
                case TRASH -> {
                    line(g, 3, 6, 21, 6);
                    line(g, 9, 3, 15, 3);
                    round(g, 6, 6, 12, 15, 2);
                    line(g, 10, 10, 10, 17);
                    line(g, 14, 10, 14, 17);
                }
                case CHECK -> {
                    line(g, 4, 12, 9, 17);
                    line(g, 9, 17, 20, 6);
                }
                case CLOCK -> {
                    g.draw(new Ellipse2D.Double(4, 4, 16, 16));
                    line(g, 12, 7, 12, 12);
                    line(g, 12, 12, 15, 14);
                }
                case SENT -> {
                    line(g, 4, 12, 9, 17);
                    line(g, 9, 17, 20, 6);
                }
                case DELIVERED, READ -> {
                    line(g, 2, 12, 7, 17);
                    line(g, 7, 17, 18, 6);
                    line(g, 12, 17, 23, 6);
                }
                case CONNECTION_DIRECT, CONNECTION_RELAYED -> {
                    g.setColor(new Color(0x303036));
                    g.fill(new Ellipse2D.Double(0, 0, 24, 24));
                    g.setColor(new Color(kind == Kind.CONNECTION_DIRECT ? 0x35b86b : 0xe5a84b));
                    g.fill(new Ellipse2D.Double(3, 3, 18, 18));
                }
                case DELIVERY_ERROR -> {
                    g.draw(new Ellipse2D.Double(4, 4, 16, 16));
                    line(g, 12, 8, 12, 13);
                    g.fill(new Ellipse2D.Double(11, 15, 2, 2));
                }
                case CLOSE -> {
                    line(g, 5, 5, 19, 19);
                    line(g, 19, 5, 5, 19);
                }
                case PLAY -> {
                    line(g, 8, 4, 20, 12);
                    line(g, 20, 12, 8, 20);
                    line(g, 8, 20, 8, 4);
                }
                case PAUSE -> {
                    round(g, 6, 4, 4, 16, 1);
                    round(g, 14, 4, 4, 16, 1);
                }
                case DOWNLOAD -> {
                    line(g, 12, 3, 12, 15);
                    line(g, 6, 9, 12, 15);
                    line(g, 18, 9, 12, 15);
                    line(g, 4, 20, 20, 20);
                }
                case IMAGE -> {
                    round(g, 3, 3, 18, 18, 2);
                    g.draw(new Ellipse2D.Double(6, 6, 4, 4));
                    line(g, 4, 18, 11, 11);
                    line(g, 11, 11, 16, 16);
                    line(g, 16, 16, 19, 13);
                }
                case PAPERCLIP -> {
                    var p = new Path2D.Double();
                    p.moveTo(9, 15);
                    p.lineTo(16, 8);
                    p.curveTo(20, 4, 23, 9, 19, 13);
                    p.lineTo(11, 21);
                    p.curveTo(5, 26, 0, 19, 5, 14);
                    p.lineTo(14, 5);
                    p.curveTo(19, 0, 24, 7, 20, 11);
                    g.draw(p);
                }
                case SEND -> {
                    line(g, 3, 4, 21, 12);
                    line(g, 21, 12, 3, 20);
                    line(g, 3, 20, 7, 12);
                    line(g, 7, 12, 3, 4);
                    line(g, 7, 12, 16, 12);
                }
                case SAVE_EDIT -> {
                    line(g, 4, 12, 9, 17);
                    line(g, 9, 17, 20, 6);
                }
                case DOCUMENT -> {
                    var p = new Path2D.Double();
                    p.moveTo(6, 3);
                    p.lineTo(14, 3);
                    p.lineTo(20, 9);
                    p.lineTo(20, 20);
                    p.quadTo(20, 22, 18, 22);
                    p.lineTo(6, 22);
                    p.quadTo(4, 22, 4, 20);
                    p.lineTo(4, 5);
                    p.quadTo(4, 3, 6, 3);
                    p.closePath();
                    g.draw(p);
                    line(g, 14, 3, 14, 9);
                    line(g, 14, 9, 20, 9);
                    line(g, 8, 13, 16, 13);
                    line(g, 8, 17, 16, 17);
                }
                case SECURITY -> {
                    var p = new Path2D.Double();
                    p.moveTo(12, 2);
                    p.lineTo(21, 6);
                    p.lineTo(21, 11);
                    p.curveTo(21, 16, 17, 19, 12, 22);
                    p.curveTo(7, 19, 3, 16, 3, 11);
                    p.lineTo(3, 6);
                    p.closePath();
                    g.draw(p);
                    line(g, 8, 12, 11, 15);
                    line(g, 11, 15, 16, 9);
                }
            }
        } finally {
            g.dispose();
        }
        try {
            var output = new ByteArrayOutputStream();
            try (var stream = new MemoryCacheImageOutputStream(output)) {
                if (!ImageIO.write(image, "png", stream))
                    throw new IOException("PNG encoder unavailable");
            }
            return output.toByteArray();
        } finally {
            image.flush();
        }
    }

    private static void line(Graphics2D g, int x1, int y1, int x2, int y2) {
        g.drawLine(x1, y1, x2, y2);
    }

    private static void round(Graphics2D g, int x, int y, int w, int h, int r) {
        g.draw(new RoundRectangle2D.Double(x, y, w, h, r, r));
    }
}
