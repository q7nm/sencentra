package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.DAY;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.MIB;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.quantity;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.size;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.units;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;

import org.gnome.gtk.Box;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsMetrics;

public final class StorageSettingsPage {

    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Runnable changed;

    public StorageSettingsPage(SettingsForm form) {
        this.form = form;
        this.panel = form.panel();
        this.runtime = form.runtime();
        this.changed = form.changed();
    }

    public void show() {
        form.page("Local storage");
        var files = runtime.getFileOperations();
        panel.readStage(files::policyAsync, policy -> {
            form.section("Storage usage");
            Box report = new Box(Orientation.VERTICAL, 10);
            form.append(report);
            Label freshness = label("Loading storage report…");
            freshness.addCssClass("dim-label");
            form.append(freshness);
            var allocated = new SettingsMetrics.Usage("Allocated local quota", true);
            report.append(allocated.widget());
            var stored = new SettingsMetrics.Usage("Stored local files / quota", true);
            report.append(stored.widget());
            var outstanding = new SettingsMetrics.Usage("Outstanding reservations / quota", true);
            report.append(outstanding.widget());
            var reusable = new SettingsMetrics.Usage("Reusable database space", false);
            report.append(reusable.widget());
            var database = new SettingsMetrics.Detail("Database");
            report.append(database.widget());
            var sidecars = new SettingsMetrics.Detail("Database sidecars");
            report.append(sidecars.widget());
            var history = new SettingsMetrics.Detail("Encrypted history");
            report.append(history.widget());
            var other = new SettingsMetrics.Detail("Other profile data");
            report.append(other.widget());
            var disk = new SettingsMetrics.Detail("Free disk");
            report.append(disk.widget());
            var relay = new SettingsMetrics.Detail("Relay text / files");
            report.append(relay.widget());
            var allocation = new SettingsMetrics.Detail("Relay allocation");
            report.append(allocation.widget());
            var transfers = new SettingsMetrics.Detail("Local transfers");
            report.append(transfers.widget());
            var reservations = new SettingsMetrics.Detail("Relay reservations");
            report.append(reservations.widget());
            panel.watch(report, 5000, files::storageReport, value -> {
                allocated.set(value.localReservedBytes(), value.localQuotaBytes());
                stored.set(value.localStoredBytes(), value.localQuotaBytes());
                outstanding.set(Math.max(0, value.localReservedBytes() - value.localStoredBytes()),
                        value.localQuotaBytes());
                reusable.set(value.reusableDatabaseBytes(), value.databaseBytes());
                database.set(size(value.databaseBytes()));
                sidecars.set(size(value.sidecarBytes()));
                history.set(size(value.historyPayloadBytes()));
                other.set(size(value.profileOtherBytes()));
                disk.set(size(value.freeDiskBytes()));
                relay.set(size(value.relayMessageBytes()) + " / " + size(value.relayFileBytes()));
                allocation.set(size(value.relayReservedBytes()));
                transfers.set(Long.toString(value.localTransfers()));
                reservations.set(Long.toString(value.relayReservations()));
                freshness.setText("Storage statistics up to date");
            }, () -> freshness.setText("Storage statistics unavailable"));
            form.section("File retention and quotas");
            Entry accept = form.entry("Automatically accept files from contacts up to (MiB; 0 = off)",
                    units(policy.autoAcceptBytes(), MIB), 32);
            Entry quota = form.entry("Local encrypted file quota (MiB)", units(policy.quotaBytes(), MIB), 32);
            Entry retention = form.entry("Keep completed files (days; 0 = indefinitely)",
                    policy.retentionMillis() % DAY == 0 ? Long.toString(policy.retentionMillis() / DAY) : "", 8);
            FileStoragePolicy[] saved = { policy };
            form.primary("Save file storage policy", () -> {
                FileStoragePolicy next;
                try {
                    long duration = quantity(retention, DAY, 365L * DAY);
                    next = new FileStoragePolicy(quantity(accept, MIB, 1024 * MIB),
                            quantity(quota, MIB, FileStoragePolicy.MAX_QUOTA), duration);
                } catch (RuntimeException e) {
                    form.invalid();
                    return;
                }
                Runnable save = () -> panel.stage(() -> files.setPolicy(next).completion(), _ -> {
                    saved[0] = next;
                    form.saved("File storage policy saved.");
                });
                if (next.retentionMillis() > 0 && next.retentionMillis() != saved[0].retentionMillis())
                    form.confirmDestructive(
                            "Changing automatic retention can permanently remove old local file copies, including copies not exported elsewhere. Continue?",
                            "Save policy", save);
                else
                    save.run();
            });
            form.section("Maintenance");
            Entry age = form.entry("Clean completed copies older than (days)", "30", 6);
            var all = form.check("Include files not exported to another location", false);
            form.destructive("Clean local file copies…", () -> {
                long before;
                try {
                    before = Math.max(0, System.currentTimeMillis() - quantity(age, DAY, 36500L * DAY));
                } catch (RuntimeException e) {
                    form.invalid();
                    return;
                }
                boolean include = all.getActive();
                form.confirmDestructive(include
                        ? "Permanently remove matching completed local copies, including files not exported elsewhere?"
                        : "Permanently remove matching exported local copies?", "Clean copies",
                        () -> panel.stage(() -> files.cleanStorage(before, include, true).completion(), result -> {
                            changed.run();
                            panel.toast("Removed " + result.transfers() + " copies.");
                        }));
            });
            form.section("Reclaim database space");
            form.button("Compact database…", () -> {
                form.confirm(
                        "Reclaim unused database space? This can take time and requires free disk space and no active file transfers.",
                        "Compact", () -> panel.stage(() -> files.optimizeStorage(true).completion(), result -> {
                            changed.run();
                            panel.toast("Database: " + size(result.beforeBytes()) + " → " + size(result.afterBytes()));
                        }));
            });
        });
    }
}
