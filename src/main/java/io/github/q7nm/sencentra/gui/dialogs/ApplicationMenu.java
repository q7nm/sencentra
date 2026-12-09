package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.IOException;
import java.util.Properties;
import java.util.function.BooleanSupplier;

import org.gnome.adw.AboutDialog;
import org.gnome.adw.ApplicationWindow;
import org.gnome.adw.HeaderBar;
import org.gnome.gio.Menu;
import org.gnome.gio.SimpleAction;
import org.gnome.gtk.License;
import org.gnome.gtk.MenuButton;
import org.jspecify.annotations.Nullable;

import io.github.q7nm.sencentra.gui.widgets.ApplicationIcon;

public final class ApplicationMenu {

    private static final String PROJECT_URL = "https://github.com/q7nm/sencentra";

    private ApplicationMenu() {
    }

    public static MenuButton install(ApplicationWindow window, HeaderBar header, Runnable settings,
            BooleanSupplier available) {
        addAction(window, "settings", () -> {
            if (available.getAsBoolean() && window.getVisibleDialog() == null)
                settings.run();
        });
        addAction(window, "about", () -> {
            if (available.getAsBoolean() && window.getVisibleDialog() == null)
                showAbout(window);
        });
        var model = new Menu();
        model.append(tr("Settings"), "win.settings");
        model.append(tr("About Sencentra"), "win.about");
        var button = new MenuButton();
        button.setIconName("open-menu-symbolic");
        button.setTooltipText(tr("Main Menu"));
        button.setPrimary(true);
        button.setMenuModel(model);
        header.packEnd(button);
        return button;
    }

    private static void addAction(ApplicationWindow window, String name, Runnable handler) {
        var action = new SimpleAction(name, null);
        action.onActivate(_ -> handler.run());
        window.addAction(action);
    }

    private static void showAbout(ApplicationWindow window) {
        var dialog = new AboutDialog();
        dialog.setApplicationName("Sencentra");
        dialog.setApplicationIcon(ApplicationIcon.resolve(window));
        dialog.setDeveloperName("q7nm");
        @Nullable
        String[] developers = { "q7nm" };
        dialog.setDevelopers(developers);
        dialog.setVersion(version());
        dialog.setComments(
                tr("Sencentra is a prototype of a secure peer-to-peer messaging system with adaptive route discovery, relay nodes, and end-to-end encryption."));
        dialog.setWebsite(PROJECT_URL);
        dialog.setIssueUrl(PROJECT_URL + "/issues");
        dialog.setLicenseType(License.GPL_3_0_ONLY);
        dialog.present(window);
    }

    private static String version() {
        try (var stream = ApplicationMenu.class.getResourceAsStream("/sencentra-version.properties")) {
            if (stream != null) {
                var properties = new Properties();
                properties.load(stream);
                String value = properties.getProperty("version", "");
                if (!value.isBlank() && !value.startsWith("$"))
                    return value;
            }
        } catch (IOException _) {
        }
        return tr("Development build");
    }
}
