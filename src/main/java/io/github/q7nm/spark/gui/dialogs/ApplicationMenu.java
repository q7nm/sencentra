package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.gui.widgets.ApplicationIcon;
import org.gnome.adw.AboutDialog;
import org.gnome.adw.ApplicationWindow;
import org.gnome.adw.HeaderBar;
import org.gnome.gio.Menu;
import org.gnome.gio.SimpleAction;
import org.gnome.gtk.License;
import org.gnome.gtk.MenuButton;

import java.io.IOException;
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
        dialog.setApplicationIcon(ApplicationIcon.resolve(window));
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

}
