package io.github.q7nm.sencentra.gui.startup;

import org.gnome.gtk.CssProvider;
import org.gnome.gtk.Gtk;
import org.gnome.gtk.Window;

public final class StartupStyle {

    private static CssProvider styles;

    private StartupStyle() {
    }

    public static void install(Window window) {
        if (styles != null)
            return;
        styles = new CssProvider();
        styles.loadFromString("""
                .sencentra-startup-emblem {
                    background-color: alpha(@accent_bg_color,0.22);
                    border-radius: 32px;
                }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(), styles, 600);
    }
}
