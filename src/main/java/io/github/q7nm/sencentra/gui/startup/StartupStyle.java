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
                    background-color: alpha(#4879c5,0.22);
                    border-radius: 32px;
                }
                .sencentra-startup-password {
                    border-radius: 8px;
                    min-height: 28px;
                    padding: 4px 8px;
                }
                .sencentra-startup-submit {
                    border-radius: 10px;
                    min-height: 32px;
                }
                .sencentra-startup-secondary {
                    border: none;
                    box-shadow: none;
                    background-image: none;
                    background-color: transparent;
                    border-radius: 9px;
                    padding: 7px 8px;
                }
                .sencentra-startup-secondary:hover {
                    background-color: alpha(currentColor,0.075);
                }
                .sencentra-startup-secondary:active {
                    background-color: alpha(currentColor,0.15);
                }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(), styles, 600);
    }
}
