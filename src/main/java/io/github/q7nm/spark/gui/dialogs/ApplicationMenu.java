package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.gui.GtkApplication;
import org.gnome.adw.AboutDialog;
import org.gnome.adw.ApplicationWindow;
import org.gnome.adw.HeaderBar;
import org.gnome.gio.Menu;
import org.gnome.gio.SimpleAction;
import org.gnome.gtk.IconTheme;
import org.gnome.gtk.License;
import org.gnome.gtk.MenuButton;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Properties;
import java.util.function.BooleanSupplier;

public final class ApplicationMenu {
    private static final String PROJECT_URL = "https://github.com/q7nm/spark-p2p";

    private ApplicationMenu() {}

    public static MenuButton install(ApplicationWindow window, HeaderBar header, Runnable settings,
                                     BooleanSupplier available) {
        addAction(window, "settings", () -> {
            if (available.getAsBoolean() && window.getVisibleDialog() == null) settings.run();
        });
        addAction(window, "about", () -> {
            if (available.getAsBoolean() && window.getVisibleDialog() == null) showAbout(window);
        });
        var model = new Menu();
        model.append("Settings", "win.settings");
        model.append("About SPARK", "win.about");
        var button = new MenuButton();
        button.setIconName("open-menu-symbolic");
        button.setTooltipText("Main Menu");
        button.setPrimary(true);
        button.setMenuModel(model);
        header.packEnd(button);
        return button;
    }

    private static void addAction(ApplicationWindow window, String name, Runnable handler) {
        var action = new SimpleAction(name, null);
        action.onActivate(ignored -> handler.run());
        window.addAction(action);
    }

    private static void showAbout(ApplicationWindow window) {
        var dialog = new AboutDialog();
        dialog.setApplicationName("SPARK");
        dialog.setApplicationIcon(applicationIcon(window));
        dialog.setDeveloperName("q7nm");
        dialog.setDevelopers(new String[]{"q7nm"});
        dialog.setVersion(version());
        dialog.setComments("Secure Peer-to-peer Adaptive Routing Kernel. Secure peer-to-peer messaging.");
        dialog.setWebsite(PROJECT_URL);
        dialog.setIssueUrl(PROJECT_URL + "/issues");
        dialog.setLicenseType(License.GPL_3_0_ONLY);
        dialog.present(window);
    }

    private static String version() {
        try (var stream = ApplicationMenu.class.getResourceAsStream("/spark-version.properties")) {
            if (stream != null) {
                var properties = new Properties();
                properties.load(stream);
                String value = properties.getProperty("version", "");
                if (!value.isBlank() && !value.startsWith("$")) return value;
            }
        } catch (IOException ignored) {}
        return "Development build";
    }

    private static String applicationIcon(ApplicationWindow window) {
        String id = GtkApplication.APPLICATION_ID;
        var theme = IconTheme.getForDisplay(window.getDisplay());
        if (theme.hasIcon(id)) return id;
        String filename = id + ".svg";
        // Maven runs and portable packages may not have installed the desktop icon.
        try (var stream = ApplicationMenu.class.getResourceAsStream(
                "/icons/hicolor/scalable/apps/" + filename)) {
            if (stream != null) {
                var directory = Files.createTempDirectory("spark-icon-");
                directory.toFile().deleteOnExit();
                var icon = directory.resolve(filename);
                icon.toFile().deleteOnExit();
                Files.copy(stream, icon);
                theme.addSearchPath(directory.toString());
                if (theme.hasIcon(id)) return id;
            }
        } catch (IOException | RuntimeException ignored) {}
        return "application-x-executable";
    }
}
