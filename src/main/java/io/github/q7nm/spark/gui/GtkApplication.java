package io.github.q7nm.spark.gui;

import org.gnome.gio.ApplicationFlags;
import org.gnome.gtk.Align;
import org.gnome.gtk.Application;
import org.gnome.gtk.ApplicationWindow;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

public final class GtkApplication {

    private GtkApplication() {
    }

    public static void run(String nodeId, String profileName, int port) {
        Application application = new Application("io.github.q7nm.spark", ApplicationFlags.NON_UNIQUE);
        ApplicationWindow[] active = new ApplicationWindow[1];

        application.onActivate(() -> {
            if (active[0] != null) {
                active[0].present();
                return;
            }

            ApplicationWindow window = new ApplicationWindow(application);
            active[0] = window;
            window.setTitle("SPARK");
            window.setDefaultSize(960, 640);

            Box content = new Box(Orientation.VERTICAL, 12);
            content.setMarginTop(24);
            content.setMarginBottom(24);
            content.setMarginStart(24);
            content.setMarginEnd(24);

            Label title = new Label("SPARK");
            title.addCssClass("title-1");
            title.setHalign(Align.START);
            content.append(title);

            Label status = new Label("Node running · TCP port " + port);
            status.setHalign(Align.START);
            content.append(status);

            Label profile = new Label(profileName == null || profileName.isBlank() ? "Local profile" : profileName);
            profile.setHalign(Align.START);
            profile.setWrap(true);
            content.append(profile);

            Label identity = new Label(nodeId);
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
            window.present();
        });

        int result = application.run(new String[0]);
        if (result != 0) {
            throw new IllegalStateException("GTK application exited with status " + result);
        }
    }
}
