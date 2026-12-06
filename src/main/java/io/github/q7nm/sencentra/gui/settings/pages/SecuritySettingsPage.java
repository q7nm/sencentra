package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PasswordEntry;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;

public final class SecuritySettingsPage {

    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;

    public SecuritySettingsPage(SettingsForm form) {
        this.form = form;
        this.panel = form.panel();
        this.runtime = form.runtime();
    }

    private PasswordEntry password(String title) {
        Box row = new Box(Orientation.VERTICAL, 5);
        Label caption = label(title);
        caption.addCssClass("dim-label");
        row.append(caption);
        PasswordEntry field = new PasswordEntry();
        row.append(field);
        form.append(row);
        return field;
    }

    public void show() {
        form.page("Security");
        form.section("Master password");
        form.info(
                "Change the master password used to unlock your local encrypted profile. Identity and history remain unchanged.");
        PasswordEntry current = password("Current password");
        PasswordEntry next = password("New password (at least 8 characters)");
        PasswordEntry repeat = password("Repeat new password");
        form.primary("Change master password", () -> {
            if (panel.busy || panel.closed)
                return;
            char[] oldSecret = current.getText().toCharArray(), newSecret = next.getText().toCharArray(),
                    repeated = repeat.getText().toCharArray();
            current.setText("");
            next.setText("");
            repeat.setText("");
            boolean matches = newSecret.length >= 8 && Arrays.equals(newSecret, repeated);
            Arrays.fill(repeated, '\0');
            Runnable wipe = () -> {
                Arrays.fill(oldSecret, '\0');
                Arrays.fill(newSecret, '\0');
            };
            if (!matches) {
                wipe.run();
                panel.status.setText("Passwords must match and contain at least 8 characters.");
                return;
            }
            panel.stage(() -> {
                try {
                    runtime.changeMasterPassword(oldSecret, newSecret);
                    return CompletableFuture.completedFuture(null);
                } catch (Exception e) {
                    return CompletableFuture.failedFuture(e);
                }
            }, ignored -> form.saved("Master password changed."), wipe);
        });
    }
}
