package io.github.q7nm.sencentra.gui.settings.pages;

import io.github.q7nm.sencentra.config.AppearanceTheme;
import io.github.q7nm.sencentra.gui.settings.ThemeStyle;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;

import java.sql.SQLException;

public final class AppearanceSettingsPage {

    private final SettingsForm form;

    public AppearanceSettingsPage(SettingsForm form) {
        this.form = form;
    }

    public void show() {
        form.page("Appearance");
        form.section("Theme");
        var panel = form.panel();
        var row = form.choice("Color scheme", ThemeStyle.current().ordinal(),
                "System", "Light", "Dark");
        row.onNotify("selected", ignored -> {
            if (panel.closed || !panel.currentPage(row))
                return;
            int index = row.getSelected();
            var themes = AppearanceTheme.values();
            var current = ThemeStyle.current();
            if (index < 0 || index >= themes.length || themes[index] == current)
                return;
            if (panel.busy) {
                row.setSelected(current.ordinal());
                return;
            }
            var next = themes[index];
            panel.run(() -> {
                try {
                    form.runtime().setAppearanceTheme(next);
                    return true;
                } catch (SQLException | RuntimeException error) {
                    return false;
                }
            }, saved -> {
                if (saved) {
                    ThemeStyle.apply(next);
                    panel.toast("Appearance saved.");
                } else {
                    row.setSelected(current.ordinal());
                    panel.status.setText("Could not save appearance.");
                }
            });
        });
    }
}
