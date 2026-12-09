package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.sql.SQLException;

import io.github.q7nm.sencentra.config.preferences.AppearanceTheme;
import io.github.q7nm.sencentra.gui.ThemeStyle;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;

public final class AppearanceSettingsPage {

    private final SettingsForm form;

    public AppearanceSettingsPage(SettingsForm form) {
        this.form = form;
    }

    public void show() {
        form.page(tr("Appearance"));
        form.section(tr("Theme"));
        var panel = form.panel();
        var row = form.choice(tr("Color scheme"), ThemeStyle.current().ordinal(), tr("System"), tr("Light"), tr("Dark"));
        row.onNotify("selected", _ -> {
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
                    panel.toast(tr("Appearance saved."));
                } else {
                    row.setSelected(current.ordinal());
                    panel.status.setText(tr("Could not save appearance."));
                }
            });
        });
    }
}
