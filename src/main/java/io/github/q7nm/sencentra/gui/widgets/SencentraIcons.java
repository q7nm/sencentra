package io.github.q7nm.sencentra.gui.widgets;

import java.io.IOException;
import java.util.Locale;

import org.gnome.gio.File;
import org.gnome.gio.FileIcon;
import org.gnome.gio.Gio;
import org.gnome.gio.Resource;
import org.gnome.gtk.Image;
import org.javagi.base.GErrorException;

public final class SencentraIcons {

    private static final String PREFIX = "/io/github/q7nm/sencentra/icons/";

    public enum Kind {

        APPEARANCE("categories"),
        NETWORK("categories"),
        PRIVACY("categories"),
        BELL("categories"),
        RELAY("categories"),
        STORAGE("categories"),
        BACKUP("categories"),
        SECURITY("categories"),
        CHAT("categories"),
        CONTACTS("categories"),
        ARCHIVE("categories"),
        PLUS("actions"),
        SEARCH("actions"),
        SETTINGS("categories"),
        LOGOUT("actions"),
        LEFT("actions"),
        RIGHT("actions"),
        PIN("actions"),
        DOWN("actions"),
        REPLY("actions"),
        COPY("actions"),
        EDIT("actions"),
        FORWARD("actions"),
        RETRY("actions"),
        TRASH("actions"),
        CHECK("actions"),
        CLOSE("actions"),
        PLAY("actions"),
        PAUSE("actions"),
        DOWNLOAD("actions"),
        IMAGE("mimetypes"),
        CLOCK("status"),
        SENT("status"),
        DELIVERED("status"),
        READ("status", false),
        DELIVERY_ERROR("status", false),
        PAPERCLIP("actions"),
        SEND("actions", false),
        SAVE_EDIT("actions", false),
        DOCUMENT("mimetypes"),
        CONNECTION_DIRECT("status", false),
        CONNECTION_RELAYED("status", false);

        private final String path;

        Kind(String category) {
            this(category, true);
        }

        Kind(String category, boolean symbolic) {
            path = PREFIX + category + "/sencentra-" + name().toLowerCase(Locale.ROOT).replace('_', '-')
                    + (symbolic ? "-symbolic.svg" : ".svg");
        }

        String resourcePath() {
            return path;
        }
    }

    static {
        register();
    }

    private SencentraIcons() {
    }

    public static Image create(Kind kind) {
        return create(kind, 18);
    }

    public static Image create(Kind kind, int size) {
        var file = File.forUri("resource://" + kind.resourcePath());
        Image icon = Image.fromGicon(new FileIcon(file));
        icon.setPixelSize(size);
        icon.setSizeRequest(size, size);
        return icon;
    }

    public static void verifyResources() throws GErrorException {
        for (Kind kind : Kind.values()) {
            if (Gio.resourcesLookupData(kind.resourcePath()).length == 0)
                throw new IllegalStateException("Empty bundled icon: " + kind.resourcePath());
        }
    }

    private static void register() {
        try (var input = SencentraIcons.class.getResourceAsStream("/sencentra-icons.gresource")) {
            if (input == null)
                throw new IOException("Missing sencentra-icons.gresource");
            Resource resource = Resource.fromData(input.readAllBytes());
            Gio.resourcesRegister(resource);
        } catch (IOException | GErrorException failure) {
            throw new IllegalStateException("Cannot register bundled icons", failure);
        }
    }
}
