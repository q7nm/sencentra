package io.github.q7nm.sencentra.gui.settings;

import org.gnome.adw.ColorScheme;
import org.gnome.adw.StyleManager;

import io.github.q7nm.sencentra.config.preferences.AppearanceTheme;

public final class ThemeStyle {

    private ThemeStyle() {
    }

    public static void apply(AppearanceTheme theme) {
        StyleManager.getDefault().setColorScheme(switch (theme) {
            case SYSTEM -> ColorScheme.PREFER_LIGHT;
            case LIGHT -> ColorScheme.FORCE_LIGHT;
            case DARK -> ColorScheme.FORCE_DARK;
        });
    }

    public static AppearanceTheme current() {
        return switch (StyleManager.getDefault().getColorScheme()) {
            case FORCE_LIGHT -> AppearanceTheme.LIGHT;
            case FORCE_DARK -> AppearanceTheme.DARK;
            default -> AppearanceTheme.SYSTEM;
        };
    }
}
