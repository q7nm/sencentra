package io.github.q7nm.sencentra.gui.widgets;

import io.github.q7nm.sencentra.gui.GtkApplication;
import org.gnome.gtk.IconTheme;
import org.gnome.gtk.Window;

import java.io.IOException;
import java.nio.file.Files;

/** Shared app icon lookup for windows and the About dialog. */
public final class ApplicationIcon {
    private ApplicationIcon() {
    }

    public static String resolve(Window window) {
        String id = GtkApplication.APPLICATION_ID;
        var theme = IconTheme.getForDisplay(window.getDisplay());
        if (theme.hasIcon(id))
            return id;
        String filename = id + ".svg";
        // Maven runs and portable packages may not have installed the desktop icon.
        try (var stream = ApplicationIcon.class.getResourceAsStream(
                "/icons/hicolor/scalable/apps/" + filename)) {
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
        } catch (IOException | RuntimeException ignored) {
        }
        return "application-x-executable";
    }
}
