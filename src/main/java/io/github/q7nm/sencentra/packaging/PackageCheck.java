package io.github.q7nm.sencentra.packaging;

import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.gnome.adw.Adw;
import org.gnome.adw.AlertDialog;
import org.gnome.adw.Application;
import org.gnome.adw.ApplicationWindow;
import org.gnome.adw.HeaderBar;
import org.gnome.adw.ToolbarView;
import org.gnome.gio.ApplicationFlags;
import org.gnome.glib.GLib;
import org.gnome.gtk.Button;
import org.gnome.gtk.FileDialog;
import org.gnome.gtk.Gtk;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;

import io.github.q7nm.sencentra.gui.MacWindowActivation;
import io.github.q7nm.sencentra.gui.startup.GtkApplication;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.storage.DatabaseManager;

public final class PackageCheck {

    private PackageCheck() {
    }

    private static void checkNetty() throws Exception {
        var group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try {
            var server = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInboundHandlerAdapter())
                    .bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).sync().channel();
            try {
                if (!server.isActive())
                    throw new IllegalStateException("Netty NIO bind failed");
                var codec = new LengthFieldBasedFrameDecoder(1024, 0, 4, 0, 4);
                var reader = new ReadTimeoutHandler(1);
                var writer = new WriteTimeoutHandler(1);
                var channel = new EmbeddedChannel(codec, reader, writer);
                try {
                    var input = Unpooled.buffer(8).writeInt(4).writeInt(42);
                    if (!channel.writeInbound(input))
                        throw new IllegalStateException("Netty codec smoke check");
                    ByteBuf decoded = channel.readInbound();
                    try {
                        if (decoded.readableBytes() != 4 || decoded.readInt() != 42)
                            throw new IllegalStateException("Netty codec payload mismatch");
                    } finally {
                        decoded.release();
                    }
                } finally {
                    channel.finishAndReleaseAll();
                }
            } finally {
                server.close().sync();
            }
        } finally {
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    public static void main(String[] args) throws Exception {
        checkNetty();
        Class.forName("org.sqlite.JDBC");
        Path database = Files.createTempFile("sencentra-package-check-", ".db");
        try {
            try (var db = new DatabaseManager(database).getConnection();
                    var stmt = db.createStatement();
                    var row = stmt.executeQuery("SELECT 1")) {
                if (!row.next() || row.getInt(1) != 1)
                    throw new IllegalStateException("SQLite DatabaseManager smoke check");
            }
        } finally {
            Files.deleteIfExists(database);
        }
        var argon = new Argon2BytesGenerator();
        argon.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withSalt(new byte[16]).withMemoryAsKB(32)
                .withIterations(2).build());
        byte[] key = new byte[32];
        argon.generateBytes(new byte[] { 1, 2, 3 }, key);
        if (Arrays.equals(key, new byte[32]))
            throw new IllegalStateException("Argon2 smoke check");
        Arrays.fill(key, (byte) 0);
        if (Gtk.getMajorVersion() != 4 || Gtk.getMinorVersion() < 14)
            throw new IllegalStateException("GTK 4.14 or later is required");
        FileDialog.getType();
        if (Adw.getMajorVersion() != 1 || Adw.getMinorVersion() < 5)
            throw new IllegalStateException("Libadwaita 1.5 or later is required");
        AlertDialog.getType();
        SencentraIcons.verifyResources();
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")
                && !Arrays.asList(args).contains("--gui")) {
            if (!GraphicsEnvironment.isHeadless())
                throw new IllegalStateException("macOS AWT must be headless");
            var image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
            var graphics = image.createGraphics();
            try {
                graphics.fillRect(0, 0, 2, 2);
            } finally {
                graphics.dispose();
                image.flush();
            }
        }
        if (Arrays.asList(args).contains("--gui")) {
            var clicked = new AtomicBoolean();
            Application application = new Application(GtkApplication.APPLICATION_ID, ApplicationFlags.NON_UNIQUE);
            application.onActivate(() -> {
                ApplicationWindow window = new ApplicationWindow(application);
                window.setTitle("Sencentra package check");
                Button button = Button.withLabel("Sencentra");
                ToolbarView toolbar = new ToolbarView();
                toolbar.addTopBar(new HeaderBar());
                toolbar.setContent(button);
                window.setContent(toolbar);
                button.onClicked(() -> {
                    clicked.set(true);
                    window.close();
                });
                window.present();
                MacWindowActivation.activateAfterPresent();
                GLib.timeoutAdd(GLib.PRIORITY_DEFAULT, 400, () -> {
                    if (!button.getMapped())
                        return true;
                    button.emitClicked();
                    return false;
                });
                GLib.timeoutAdd(GLib.PRIORITY_DEFAULT, 15000, () -> {
                    if (!clicked.get())
                        window.close();
                    return false;
                });
            });
            if (application.run(new String[0]) != 0 || !clicked.get())
                throw new IllegalStateException("Libadwaita mapped window and clicked signal smoke check");
        }
        System.out.println("Sencentra package check passed; GTK " + Gtk.getMajorVersion() + "." + Gtk.getMinorVersion()
                + "; Libadwaita " + Adw.getMajorVersion() + "." + Adw.getMinorVersion());
        String marker = System.getenv("SENCENTRA_PACKAGE_CHECK_MARKER");
        if (marker != null)
            Files.writeString(Path.of(marker), "OK");
    }
}
