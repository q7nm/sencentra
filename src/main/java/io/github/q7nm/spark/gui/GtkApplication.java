package io.github.q7nm.spark.gui;

import io.github.q7nm.spark.app.NodeRuntime;
import org.gnome.gio.ApplicationFlags;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Application;
import org.gnome.gtk.ApplicationWindow;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PasswordEntry;

import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

public final class GtkApplication {

    private GtkApplication() {
    }

    @FunctionalInterface
    public interface Startup {
        Session open(char[] password, char[] confirmation) throws Exception;
    }

    public record Session(NodeRuntime runtime, String nodeId, String profileName, int port) {
    }

    public static void run(BooleanSupplier vaultExists, Startup startup) throws Exception {
        Application application = new Application("io.github.q7nm.spark", ApplicationFlags.NON_UNIQUE);
        AtomicReference<Session> session = new AtomicReference<>();
        ApplicationWindow[] active = new ApplicationWindow[1];

        try {
            try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
                application.onActivate(() -> {
                    if (active[0] != null) {
                        active[0].present();
                        return;
                    }
                    ApplicationWindow window = new ApplicationWindow(application);
                    active[0] = window;
                    window.setTitle("SPARK");
                    window.setDefaultSize(480, 360);
                    showUnlock(window, worker, session, vaultExists, startup);
                    window.present();
                });
                int result = application.run(new String[0]);
                if (result != 0) {
                    throw new IllegalStateException("GTK application exited with status " + result);
                }
            }
        } finally {
            Session opened = session.get();
            if (opened != null) opened.runtime().close();
        }
    }

    private static void showUnlock(ApplicationWindow window, ExecutorService worker,
            AtomicReference<Session> session, BooleanSupplier vaultExists, Startup startup) {
        Box content = panel();
        Label title = new Label("SPARK");
        title.addCssClass("title-1");
        content.append(title);
        Label prompt = new Label("");
        prompt.setWrap(true);
        content.append(prompt);
        PasswordEntry password = new PasswordEntry();
        content.append(password);
        Label repeatLabel = new Label("Repeat master password");
        content.append(repeatLabel);
        PasswordEntry confirmation = new PasswordEntry();
        content.append(confirmation);
        Label status = new Label("");
        status.setWrap(true);
        content.append(status);
        Button submit = Button.withLabel("Unlock");
        content.append(submit);
        Button quit = Button.withLabel("Quit");
        content.append(quit);

        boolean[] busy = {false};
        boolean[] create = {!vaultExists.getAsBoolean()};
        Runnable refresh = () -> {
            prompt.setText(create[0] ? "Create master password" : "Enter master password");
            repeatLabel.setVisible(create[0]);
            confirmation.setVisible(create[0]);
            submit.setLabel(create[0] ? "Create profile" : "Unlock");
        };
        refresh.run();
        window.onCloseRequest(() -> busy[0]);
        quit.onClicked(window::close);
        submit.onClicked(() -> {
            if (busy[0]) return;
            char[] secret = password.getText().toCharArray();
            char[] repeated = create[0] ? confirmation.getText().toCharArray() : null;
            password.setText("");
            confirmation.setText("");
            if (create[0] && !Arrays.equals(secret, repeated)) {
                Arrays.fill(secret, '\0');
                Arrays.fill(repeated, '\0');
                status.setText("Passwords do not match.");
                return;
            }
            busy[0] = true;
            submit.setSensitive(false);
            quit.setSensitive(false);
            password.setSensitive(false);
            confirmation.setSensitive(false);
            status.setText("Starting SPARK…");
            worker.execute(() -> {
                Session opened = null;
                boolean existing = true;
                String error = null;
                try {
                    opened = startup.open(secret, repeated);
                    session.set(opened);
                } catch (Exception | LinkageError failure) {
                    existing = vaultExists.getAsBoolean();
                    error = "Could not unlock or start SPARK. Check the password and local network settings.";
                } finally {
                    Arrays.fill(secret, '\0');
                    if (repeated != null) Arrays.fill(repeated, '\0');
                }
                Session result = opened;
                boolean needsCreation = !existing;
                String message = error;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    busy[0] = false;
                    if (result != null) {
                        showMain(window, result);
                    } else {
                        create[0] = needsCreation;
                        refresh.run();
                        status.setText(message);
                        password.setSensitive(true);
                        confirmation.setSensitive(true);
                        submit.setSensitive(true);
                        quit.setSensitive(true);
                    }
                    return false;
                });
            });
        });
        window.setChild(content);
    }

    private static Box panel() {
        Box content = new Box(Orientation.VERTICAL, 12);
        content.setMarginTop(24);
        content.setMarginBottom(24);
        content.setMarginStart(24);
        content.setMarginEnd(24);
        return content;
    }

    private static void showMain(ApplicationWindow window, Session session) {
        window.setDefaultSize(960, 640);
        Box content = panel();
        Label title = new Label("SPARK");
        title.addCssClass("title-1");
        title.setHalign(Align.START);
        content.append(title);
        Label status = new Label("Node running · TCP port " + session.port());
        status.setHalign(Align.START);
        content.append(status);
        String profileName = session.profileName();
        Label profile = new Label(profileName == null || profileName.isBlank() ? "Local profile" : profileName);
        profile.setHalign(Align.START);
        profile.setWrap(true);
        content.append(profile);
        Label identity = new Label(session.nodeId());
        identity.setSelectable(true);
        identity.setWrap(true);
        identity.setHalign(Align.START);
        content.append(identity);
        Label placeholder = new Label("Messaging interface is under development.");
        placeholder.setVexpand(true);
        content.append(placeholder);
        Button quit = Button.withLabel("Quit SPARK");
        quit.setHalign(Align.END);
        quit.onClicked(window::close);
        content.append(quit);
        window.setChild(content);
    }
}
