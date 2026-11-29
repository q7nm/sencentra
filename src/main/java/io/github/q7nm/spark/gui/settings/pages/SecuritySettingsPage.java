package io.github.q7nm.spark.gui.settings.pages;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;

import io.github.q7nm.spark.app.NodeRuntime;
import org.gnome.gtk.*;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;
import io.github.q7nm.spark.gui.settings.widgets.SettingsForm;




public final class SecuritySettingsPage {
    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;

    public SecuritySettingsPage(SettingsForm form) {
        this.form=form;this.panel=form.panel();this.runtime=form.runtime();
    }

    public void show() {
        form.page("Security");
        form.section("Master password");
        form.info("Change the master password used to unlock your local encrypted profile. Identity and history remain unchanged.");
        form.append(label("Current password"));
        PasswordEntry current = new PasswordEntry(); form.append(current);
        form.append(label("New password (at least 8 characters)"));
        PasswordEntry next = new PasswordEntry(); form.append(next);
        form.append(label("Repeat new password"));
        PasswordEntry repeat = new PasswordEntry(); form.append(repeat);
        form.button("Change master password",() -> {
            if (panel.busy || panel.closed) return;
            char[] oldSecret = current.getText().toCharArray(), newSecret = next.getText().toCharArray(),
                    repeated = repeat.getText().toCharArray();
            current.setText(""); next.setText(""); repeat.setText("");
            boolean matches = newSecret.length>=8 && Arrays.equals(newSecret,repeated);
            Arrays.fill(repeated,'\0');
            Runnable wipe = () -> { Arrays.fill(oldSecret,'\0'); Arrays.fill(newSecret,'\0'); };
            if (!matches) { wipe.run();panel.status.setText("Passwords must match and contain at least 8 characters.");return; }
            panel.stage(() -> {
                try { runtime.changeMasterPassword(oldSecret,newSecret); return CompletableFuture.completedFuture(null); }
                catch (Exception e) { return CompletableFuture.failedFuture(e); }
            },ignored -> form.saved("Master password changed."),wipe);
        });
    }
}
