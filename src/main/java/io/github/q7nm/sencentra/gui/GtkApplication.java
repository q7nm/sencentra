package io.github.q7nm.sencentra.gui;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import org.gnome.adw.Adw;
import org.gnome.adw.Application;
import org.gnome.adw.ApplicationWindow;
import org.gnome.adw.HeaderBar;
import org.gnome.adw.ToolbarView;
import org.gnome.gio.ApplicationFlags;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Gtk;
import org.gnome.gtk.Justification;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PasswordEntry;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.Window;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.ProfileAccess;
import io.github.q7nm.sencentra.backup.BackupRestore;
import io.github.q7nm.sencentra.config.AppearanceTheme;
import io.github.q7nm.sencentra.gui.chat.GtkMainWindow;
import io.github.q7nm.sencentra.gui.settings.ThemeStyle;
import io.github.q7nm.sencentra.gui.startup.GtkRestoreWindow;
import io.github.q7nm.sencentra.gui.startup.StartupStyle;
import io.github.q7nm.sencentra.gui.widgets.ApplicationIcon;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;

public final class GtkApplication {

    public static final String APPLICATION_ID = "io.github.q7nm.sencentra";

    private GtkApplication() {
    }

    @FunctionalInterface
    private interface Startup {

        Session open(char[] password, char[] confirmation) throws Exception;
    }

    @FunctionalInterface
    public interface Restore {

        BackupRestore.Result restore(Path archive, char[] password, Path recovery, char[] newPassword, boolean replace)
                throws Exception;
    }

    public record Session(NodeRuntime runtime, String nodeId, String profileName, int port, AppearanceTheme theme) {
    }

    public static void run(ProfileAccess profile, boolean networkDefaults, Integer port, String bindHost,
            String advertisedHost) throws Exception {
        if (Gtk.getMajorVersion() != 4 || Gtk.getMinorVersion() < 14)
            throw new IllegalStateException("GTK 4.14 or later is required");
        if (Adw.getMajorVersion() != 1 || Adw.getMinorVersion() < 5)
            throw new IllegalStateException("Libadwaita 1.5 or later is required");
        Startup startup = (password, confirmation) -> {
            try {
                NodeRuntime runtime = profile.createRuntime(password, confirmation, networkDefaults, port, bindHost,
                        advertisedHost);
                profile.startRuntime();
                return new Session(runtime, runtime.getNodeId(), runtime.getProfileName(), runtime.getPort(),
                        AppearanceTheme.forStartup());
            } catch (Exception | LinkageError failure) {
                try {
                    profile.closeRuntime();
                } catch (RuntimeException | LinkageError cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        };
        AppearanceTheme initialTheme = AppearanceTheme.forStartup();
        Application application = new Application(APPLICATION_ID, ApplicationFlags.NON_UNIQUE);
        ApplicationWindow[] active = new ApplicationWindow[1];

        GuiWorkers workers = new GuiWorkers();
        try (workers) {
            application.onActivate(() -> {
                if (active[0] != null) {
                    active[0].present();
                    return;
                }
                ThemeStyle.apply(initialTheme);
                ApplicationWindow window = new ApplicationWindow(application);
                window.getSettings().setProperty("gtk-label-select-on-focus", false);
                active[0] = window;
                String iconName = ApplicationIcon.resolve(window);
                Window.setDefaultIconName(iconName);
                window.setIconName(iconName);
                window.setTitle("Sencentra");
                window.setDefaultSize(440, 440);
                ToolbarView toolbar = new ToolbarView();
                var header = new HeaderBar();
                toolbar.addTopBar(header);
                window.setContent(toolbar);
                showUnlock(window, toolbar, header, workers, profile::exists, startup, profile::restore);
                window.present();
                MacWindowActivation.activateAfterPresent();
            });
            int result = application.run(new String[0]);
            if (result != 0) {
                throw new IllegalStateException("GTK application exited with status " + result);
            }
        } catch (RuntimeException | Error failure) {
            if (!workers.isTerminated())
                profile.retainAfterShutdownFailure(failure);
            throw failure;
        }
    }

    private static void showUnlock(ApplicationWindow window, ToolbarView toolbar, HeaderBar header, GuiWorkers workers,
            BooleanSupplier vaultExists, Startup startup, Restore restore) {
        ExecutorService worker = workers.commands();
        StartupStyle.install(window);
        FormFields.install(window);
        Box content = panel();
        content.addCssClass("sencentra-startup");
        Box heading = new Box(Orientation.VERTICAL, 7);
        heading.setHalign(Align.CENTER);
        Box emblem = new Box(Orientation.VERTICAL, 0);
        emblem.addCssClass("sencentra-startup-emblem");
        emblem.setSizeRequest(64, 64);
        emblem.setHalign(Align.CENTER);
        var icon = SencentraIcons.create(SencentraIcons.Kind.SECURITY, 34);
        icon.setHalign(Align.CENTER);
        icon.setValign(Align.CENTER);
        icon.setVexpand(true);
        emblem.append(icon);
        heading.append(emblem);
        Label title = new Label("Sencentra");
        title.addCssClass("title-1");
        heading.append(title);
        Label prompt = new Label("");
        prompt.setWrap(true);
        prompt.addCssClass("heading");
        heading.append(prompt);
        Label detail = new Label("");
        detail.setWrap(true);
        detail.setJustify(Justification.CENTER);
        detail.addCssClass("dim-label");
        heading.append(detail);
        content.append(heading);

        Box card = FormFields.card();
        Box passwordRow = new Box(Orientation.VERTICAL, 5);
        Label passwordLabel = new Label("Master password");
        passwordLabel.setHalign(Align.START);
        passwordLabel.addCssClass("dim-label");
        PasswordEntry password = new PasswordEntry();
        password.addCssClass("sencentra-startup-password");
        passwordRow.append(passwordLabel);
        passwordRow.append(password);
        FormFields.append(card, passwordRow);

        Box repeatRow = new Box(Orientation.VERTICAL, 5);
        Label repeatLabel = new Label("Repeat master password");
        repeatLabel.setHalign(Align.START);
        repeatLabel.addCssClass("dim-label");
        PasswordEntry confirmation = new PasswordEntry();
        confirmation.addCssClass("sencentra-startup-password");
        repeatRow.append(repeatLabel);
        repeatRow.append(confirmation);
        Revealer repeatReveal = new Revealer();
        repeatReveal.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
        repeatReveal.setChild(repeatRow);
        FormFields.append(card, repeatReveal);
        content.append(card);

        Label status = new Label("");
        status.setWrap(true);
        status.setHalign(Align.START);
        status.setVisible(false);
        content.append(status);
        Button submit = Button.withLabel("Unlock");
        submit.addCssClass("suggested-action");
        submit.addCssClass("sencentra-startup-submit");
        content.append(submit);
        Box actions = new Box(Orientation.HORIZONTAL, 8);
        actions.setHomogeneous(true);
        Button restoreButton = Button.withLabel("Restore from backup…");
        restoreButton.addCssClass("sencentra-startup-secondary");
        restoreButton.addCssClass("flat");
        Button quit = Button.withLabel("Quit");
        quit.addCssClass("sencentra-startup-secondary");
        quit.addCssClass("flat");
        actions.append(restoreButton);
        actions.append(quit);
        content.append(actions);

        BiConsumer<String, Boolean> feedback = (message, error) -> {
            UiUpdates.text(status, message);
            UiUpdates.css(status, "error", error);
            UiUpdates.css(status, "dim-label", !error);
            UiUpdates.visible(status, !message.isBlank());
        };
        boolean[] busy = { false };
        boolean[] create = { !vaultExists.getAsBoolean() };
        Runnable refresh = () -> {
            prompt.setText(create[0] ? "Create your profile" : "Welcome back");
            detail.setText(create[0] ? "Choose a master password for your local encrypted profile."
                    : "Unlock your local encrypted profile to continue.");
            if (create[0]) {
                repeatReveal.setVisible(true);
                UiUpdates.reveal(repeatReveal, true);
            } else {
                UiUpdates.reveal(repeatReveal, false);
                repeatReveal.setVisible(false);
            }
            window.setDefaultSize(440, create[0] ? 490 : 410);
            submit.setLabel(create[0] ? "Create profile" : "Unlock");
        };
        refresh.run();
        restoreButton.onClicked(() -> {
            if (busy[0])
                return;
            password.setText("");
            confirmation.setText("");
            feedback.accept("", false);
            busy[0] = true;
            content.setSensitive(false);
            new GtkRestoreWindow(window, worker, restore, () -> {
                busy[0] = false;
                create[0] = !vaultExists.getAsBoolean();
                refresh.run();
                content.setSensitive(true);
                password.grabFocus();
            }).show();
        });
        window.onCloseRequest(() -> busy[0]);
        quit.onClicked(window::close);
        Runnable unlock = () -> {
            if (busy[0])
                return;
            char[] secret = password.getText().toCharArray();
            char[] repeated = create[0] ? confirmation.getText().toCharArray() : null;
            password.setText("");
            confirmation.setText("");
            if (create[0] && !Arrays.equals(secret, repeated)) {
                Arrays.fill(secret, '\0');
                Arrays.fill(repeated, '\0');
                feedback.accept("Passwords do not match.", true);
                return;
            }
            busy[0] = true;
            submit.setSensitive(false);
            quit.setSensitive(false);
            restoreButton.setSensitive(false);
            password.setSensitive(false);
            confirmation.setSensitive(false);
            feedback.accept("Starting Sencentra…", false);
            try {
                worker.execute(() -> {
                    Session opened = null;
                    boolean existing = true;
                    String error = null;
                    try {
                        opened = startup.open(secret, repeated);
                    } catch (Exception | LinkageError failure) {
                        existing = vaultExists.getAsBoolean();
                        error = "Could not unlock or start Sencentra. Check the password and local network settings.";
                    } finally {
                        Arrays.fill(secret, '\0');
                        if (repeated != null)
                            Arrays.fill(repeated, '\0');
                    }
                    Session result = opened;
                    boolean needsCreation = !existing;
                    String message = error;
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                        busy[0] = false;
                        if (result != null) {
                            ThemeStyle.apply(result.theme());
                            new GtkMainWindow(window, toolbar, header, result, workers).show();
                        } else {
                            create[0] = needsCreation;
                            refresh.run();
                            feedback.accept(message, true);
                            password.setSensitive(true);
                            confirmation.setSensitive(true);
                            submit.setSensitive(true);
                            quit.setSensitive(true);
                            restoreButton.setSensitive(true);
                            password.grabFocus();
                        }
                        return false;
                    });
                });
            } catch (RejectedExecutionException failure) {
                Arrays.fill(secret, '\0');
                if (repeated != null)
                    Arrays.fill(repeated, '\0');
                busy[0] = false;
                password.setSensitive(true);
                confirmation.setSensitive(true);
                submit.setSensitive(true);
                quit.setSensitive(true);
                restoreButton.setSensitive(true);
                feedback.accept("Could not start Sencentra.", true);
                password.grabFocus();
            }
        };
        submit.onClicked(unlock::run);
        password.onActivate(() -> {
            if (busy[0])
                return;
            if (create[0])
                confirmation.grabFocus();
            else
                unlock.run();
        });
        confirmation.onActivate(unlock::run);
        toolbar.setContent(content);
        password.grabFocus();
    }

    private static Box panel() {
        Box content = new Box(Orientation.VERTICAL, 14);
        content.setValign(Align.CENTER);
        content.setMarginTop(22);
        content.setMarginBottom(22);
        content.setMarginStart(28);
        content.setMarginEnd(28);
        return content;
    }
}
