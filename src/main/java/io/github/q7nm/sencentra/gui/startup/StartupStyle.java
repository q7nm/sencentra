package io.github.q7nm.sencentra.gui.startup;

import org.gnome.gtk.*;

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
                    border-radius: 8px; min-height: 28px; padding: 4px 8px;
                    transition: background-color 160ms ease-out, border-color 160ms ease-out, box-shadow 160ms ease-out;
                }
                .sencentra-startup-submit {
                    border-radius: 10px; min-height: 32px;
                    transition: background-color 160ms ease-out, opacity 160ms ease-out;
                }
                .sencentra-startup-secondary {
                    border: none; box-shadow: none; background-image: none; background-color: transparent;
                    border-radius: 9px; padding: 7px 8px;
                    transition: background-color 160ms ease-out;
                }
                .sencentra-startup-secondary:hover { background-color: alpha(currentColor,0.075); }
                .sencentra-startup-secondary:active { background-color: alpha(currentColor,0.15); }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(), styles, 600);
    }
}
