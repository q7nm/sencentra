package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import org.gnome.adw.SwitchRow;
import org.gnome.glib.GLib;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.CheckButton;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.backup.BackupPolicy;
import io.github.q7nm.sencentra.backup.BackupRecoveryKeyFile;
import io.github.q7nm.sencentra.backup.BackupSelection;
import io.github.q7nm.sencentra.backup.BackupService;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.GtkFileChoice;

public final class BackupSettingsPage {

    private final GtkPanels.Panel panel;
    private final SettingsForm form;
    private long pageGeneration;
    private final BackupService service;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    public BackupSettingsPage(GtkPanels.Panel panel, NodeRuntime runtime) {
        this.panel = panel;
        form = new SettingsForm(panel, runtime, () -> {
        });
        service = runtime.getBackupService();
    }

    public void show() {
        long generation = ++pageGeneration;
        form.page("Backups");
        form.section("Encrypted archives");
        form.append(label(
                "Archives are encrypted. The identity and vault are always included. Restore requires the password used when the archive was made, or its separate recovery key."));
        form.append(label(
                "A recovery key is an optional secret 32-byte file. It can unlock only backups created with that key if you forget the original password. Generating a key alone does not protect an existing archive. Anyone with the matching key and archive can restore your identity and data. Store them separately."));
        form.button("Create backup", this::manual);
        form.button("Automatic backups", this::automatic);
        form.button("Generate recovery key file", () -> choose("Save private recovery key", GtkFileChoice.Mode.SAVE,
                "sencentra-recovery.key", path -> panel.run(() -> {
                    BackupRecoveryKeyFile.generate(path);
                    return path;
                }, saved -> {
                    panel.toast("Recovery key saved.");
                    panel.status.setText("Keep the recovery key separate from backups.");
                })));
        form.section("Restore");
        form.append(label(
                "To restore a backup, close Sencentra and reopen it. Choose Restore from backup on the unlock screen. The current profile is retained separately if replaced."));
        Label status = label("");
        form.append(status);
        Runnable update = () -> {
            var state = service.status();
            status.setText((state.running() ? "Automatic backup running"
                    : service.operationPending() ? "Backup operation pending" : "Backup service ready")
                    + "\nLast automatic backup: "
                    + (state.lastSuccessMillis() == 0 ? "Never"
                            : DATE.format(Instant.ofEpochMilli(state.lastSuccessMillis())))
                    + "\nStatus: " + state.error());
        };
        update.run();
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 1000, () -> {
            if (panel.closed || generation != pageGeneration || !panel.currentPage(status))
                return false;
            update.run();
            return true;
        });
    }

    private void section(String text) {
        pageGeneration++;
        form.page(text);
        form.section("Backup options");
        form.back("‹ Backups", this::show);
    }

    private static final class Selection {

        final CheckButton contacts, settings, profile, directory, history, attachments;

        Selection(SettingsForm form, BackupSelection saved) {
            contacts = form.check("Contacts", saved.contacts());
            settings = form.check("Settings", saved.settings());
            profile = form.check("Profile", saved.profile());
            directory = form.check("Known node directory", saved.directory());
            history = form.check("Message history", saved.history());
            attachments = form.check("Completed local attachments", saved.attachments());
            attachments.setSensitive(saved.history());
            history.onToggled(() -> {
                if (!history.getActive())
                    attachments.setActive(false);
                attachments.setSensitive(history.getActive());
            });
        }

        BackupSelection value() {
            return new BackupSelection(contacts.getActive(), settings.getActive(), profile.getActive(),
                    directory.getActive(), history.getActive(), attachments.getActive());
        }
    }

    private void choose(String title, GtkFileChoice.Mode mode, String suggested, Consumer<Path> done) {
        if (panel.closed || panel.busy)
            return;
        panel.setBusy(true);
        panel.body.setSensitive(false);
        panel.navigation.setSensitive(false);
        try {
            GtkFileChoice.choose(panel.window, title, mode, suggested, path -> {
                panel.setBusy(false);
                panel.body.setSensitive(true);
                panel.navigation.setSensitive(true);
                if (!panel.closed && path != null)
                    done.accept(path);
            });
        } catch (RuntimeException error) {
            panel.setBusy(false);
            panel.body.setSensitive(true);
            panel.navigation.setSensitive(true);
            panel.status.setText("Could not open file chooser.");
        }
    }

    private static String pathText(Path value) {
        return value == null ? "Not selected" : value.toString();
    }

    private void manual() {
        section("Create backup");
        form.section("Include in archive");
        Selection selection = new Selection(form, BackupSelection.defaults());
        form.section("Recovery");
        Box modes = new Box(Orientation.VERTICAL, 5);
        CheckButton[] recovery = FormFields.radioChoices(modes, Orientation.VERTICAL, 0, "Password only",
                "Use configured recovery key", "Use a separate recovery key file");
        form.append(modes);
        Path[] key = { null };
        Label keyLabel = label("Recovery key: not selected");
        form.append(keyLabel);
        Button keyButton = form.button("Choose recovery key…",
                () -> choose("Select private recovery key", GtkFileChoice.Mode.OPEN, null, path -> {
                    key[0] = path;
                    keyLabel.setText("Recovery key: " + pathText(path));
                }));
        Runnable recoveryChanged = () -> {
            keyButton.setVisible(FormFields.selectedChoice(recovery) == 2);
            keyLabel.setVisible(FormFields.selectedChoice(recovery) == 2);
        };
        for (CheckButton choice : recovery)
            choice.onToggled(recoveryChanged::run);
        recoveryChanged.run();
        form.primary("Save backup…", () -> {
            int mode = FormFields.selectedChoice(recovery);
            if (mode < 0 || mode > 2)
                return;
            if (mode == 1 && !service.policy().recoveryEnabled()) {
                panel.status.setText("No configured recovery key.");
                return;
            }
            if (mode == 2 && key[0] == null) {
                panel.status.setText("Choose a recovery key file.");
                return;
            }
            BackupSelection flags = selection.value();
            Path keyPath = mode == 2 ? key[0] : null;
            choose("Save encrypted backup", GtkFileChoice.Mode.SAVE,
                    "sencentra-" + LocalDate.now() + ".sencentrabackup", path -> panel.stage(() -> {
                        byte[] secret = null;
                        try {
                            if (keyPath != null)
                                secret = BackupRecoveryKeyFile.read(keyPath);
                            return service.createManual(path, flags, mode == 1, secret);
                        } catch (Exception error) {
                            return CompletableFuture.failedFuture(error);
                        } finally {
                            if (secret != null)
                                Arrays.fill(secret, (byte) 0);
                        }
                    }, saved -> {
                        panel.toast("Backup saved.");
                        panel.status.setText("Backup saved: " + saved);
                    }));
        });
    }

    private void automatic() {
        section("Automatic backups");
        BackupPolicy old = service.policy();
        form.section("Schedule");
        SwitchRow enabled = form.toggle("Enable scheduled backups", old.enabled());
        form.append(label(
                "Archives are created while Sencentra is running. Only its own older automatic backups are rotated."));
        Path[] directory = { old.directory() }, key = { null };
        Label directoryLabel = label(pathText(directory[0]));
        form.append(directoryLabel);
        form.button("Choose backup directory…",
                () -> choose("Choose existing backup directory", GtkFileChoice.Mode.DIRECTORY, null, path -> {
                    directory[0] = path;
                    directoryLabel.setText(pathText(path));
                }));
        form.append(label("Backup interval"));
        int[] hours = { 6, 12, 24, 168 };
        int selectedInterval = 0;
        for (int i = 0; i < hours.length; i++)
            if (hours[i] == old.intervalHours())
                selectedInterval = i;
        Box intervals = new Box(Orientation.VERTICAL, 5);
        CheckButton[] interval = FormFields.radioChoices(intervals, Orientation.VERTICAL, selectedInterval,
                "Every 6 hours", "Every 12 hours", "Every 24 hours", "Weekly");
        form.append(intervals);
        Entry retention = form.entry("Keep latest versions (1–30)", Integer.toString(old.retention()), 2);
        form.section("Include in archive");
        Selection selection = new Selection(form, old.selection());
        form.section("Recovery");
        SwitchRow recovery = form.toggle("Enable recovery key for new backups", old.recoveryEnabled());
        Label keyLabel = label(old.recoveryEnabled() ? "Existing configured key retained unless replaced."
                : "No recovery key selected.");
        form.append(keyLabel);
        form.button("Choose / replace recovery key…",
                () -> choose("Choose private recovery key", GtkFileChoice.Mode.OPEN, null, path -> {
                    key[0] = path;
                    recovery.setActive(true);
                    keyLabel.setText(pathText(path));
                }));
        form.primary("Save automatic backup policy", () -> {
            BackupPolicy next;
            Path keyPath = recovery.getActive() ? key[0] : null;
            try {
                next = new BackupPolicy(enabled.getActive(), directory[0], hours[FormFields.selectedChoice(interval)],
                        Integer.parseInt(retention.getText().strip()), selection.value(), recovery.getActive());
                if (next.recoveryEnabled() && !service.policy().recoveryEnabled() && keyPath == null)
                    throw new IllegalArgumentException("Recovery key required");
            } catch (RuntimeException error) {
                panel.status.setText("Check directory, retention and recovery key.");
                return;
            }
            panel.stage(() -> {
                byte[] secret = null;
                try {
                    if (keyPath != null)
                        secret = BackupRecoveryKeyFile.read(keyPath);
                    return service.configureAsync(next, secret);
                } catch (Exception error) {
                    return CompletableFuture.failedFuture(error);
                } finally {
                    if (secret != null)
                        Arrays.fill(secret, (byte) 0);
                }
            }, ignored -> {
                var saved = service.policy();
                directory[0] = saved.directory();
                directoryLabel.setText(pathText(directory[0]));
                String count = Integer.toString(saved.retention());
                if (!count.equals(retention.getText()))
                    retention.setText(count);
                key[0] = null;
                keyLabel.setText(saved.recoveryEnabled() ? "Existing configured key retained unless replaced."
                        : "No recovery key selected.");
                panel.toast("Automatic backup policy saved.");
            });
        });
        form.section("Usage");
        Label usage = label("Loading usage…");
        form.append(usage);
        panel.watchValue(usage, 10000, service::usage,
                value -> usage.setText(value.available()
                        ? value.files() + " automatic archives · "
                                + String.format(Locale.ROOT, "%.2f MiB", value.bytes() / 1048576.0)
                        : "Backup directory unavailable"),
                () -> usage.setText("Usage unavailable"));
    }
}
