package io.github.q7nm.sencentra.gui.widgets;

import java.io.IOException;
import java.nio.file.Files;

import org.gnome.gtk.IconTheme;
import org.gnome.gtk.Window;

public final class ApplicationIcon {

    public static final String APPLICATION_ID = "io.github.q7nm.sencentra";

    private ApplicationIcon() {
    }

    public static String resolve(Window window) {
        String id = APPLICATION_ID;
        var theme = IconTheme.getForDisplay(window.getDisplay());
        if (theme.hasIcon(id))
            return id;
        String filename = id + ".svg";
        try (var stream = ApplicationIcon.class.getResourceAsStream("/icons/hicolor/scalable/apps/" + filename)) {
            if (stream != null) {
                var directory = Files.createTempDirectory("sencentra-icon-");
                directory.toFile().deleteOnExit();
                var icon = directory.resolve(filename);
                icon.toFile().deleteOnExit();
                Files.copy(stream, icon);
                theme.addSearchPath(directory.toString());
                if (theme.hasIcon(id))
                    return id;
            }
        } catch (IOException | RuntimeException _) {
        }
        return "application-x-executable";
    }
}
