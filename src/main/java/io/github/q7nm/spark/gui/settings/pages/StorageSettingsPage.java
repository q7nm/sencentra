package io.github.q7nm.spark.gui.settings.pages;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.files.storage.FileStoragePolicy;
import org.gnome.gtk.*;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;
import io.github.q7nm.spark.gui.settings.widgets.SettingsForm;
import io.github.q7nm.spark.gui.settings.widgets.SettingsMetrics;



import static io.github.q7nm.spark.gui.settings.widgets.SettingsForm.*;

public final class StorageSettingsPage {
    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Runnable changed;

    public StorageSettingsPage(SettingsForm form) {
        this.form=form;this.panel=form.panel();this.runtime=form.runtime();this.changed=form.changed();
    }

    public void show() {
        form.page("Local storage");
        var files = runtime.getFileOperations();
        panel.stage(files::policyAsync, policy -> {
            form.section("File retention and quotas");
            Entry accept = form.entry("Automatically accept files from contacts up to (MiB; 0 = off)",units(policy.autoAcceptBytes(),MIB),32);
            Entry quota = form.entry("Local encrypted file quota (MiB)",units(policy.quotaBytes(),MIB),32);
            Entry retention = form.entry("Keep completed files (days; 0 = indefinitely)",
                    policy.retentionMillis()%DAY==0 ? Long.toString(policy.retentionMillis()/DAY)
                            : "",8);
            var acknowledged = form.check("I understand retention may remove old unexported copies",false);
            form.button("Save file storage policy",() -> {
                FileStoragePolicy next;
                try {
                    long duration = quantity(retention,DAY,365L*DAY);
                    if (duration>0 && duration!=policy.retentionMillis() && !acknowledged.getActive()) {
                        panel.status.setText("Confirm automatic deletion before enabling or changing retention.");
                        return;
                    }
                    next = new FileStoragePolicy(quantity(accept,MIB,1024*MIB),quantity(quota,MIB,FileStoragePolicy.MAX_QUOTA),duration);
                } catch (RuntimeException e) { form.invalid(); return; }
                panel.stage(() -> files.setPolicy(next).completion(),ignored -> { show(); changed.run(); });
            });
            form.section("Storage usage");
            Box report=new Box(Orientation.VERTICAL,10);
            report.append(label("Loading storage report…"));
            form.append(report);
            Runnable refresh = () -> panel.stage(files::storageReport, value -> {
                clear(report);
                report.append(SettingsMetrics.usage("Allocated local quota",value.localReservedBytes(),value.localQuotaBytes()));
                report.append(SettingsMetrics.detail("Stored local files",size(value.localStoredBytes())));
                report.append(SettingsMetrics.detail("Outstanding reservations",size(Math.max(0,value.localReservedBytes()-value.localStoredBytes()))));
                report.append(SettingsMetrics.detail("Database",size(value.databaseBytes())));
                report.append(SettingsMetrics.detail("Database sidecars",size(value.sidecarBytes())));
                report.append(SettingsMetrics.detail("Reusable database space",size(value.reusableDatabaseBytes())));
                report.append(SettingsMetrics.detail("Encrypted history",size(value.historyPayloadBytes())));
                report.append(SettingsMetrics.detail("Other profile data",size(value.profileOtherBytes())));
                report.append(SettingsMetrics.detail("Free disk",size(value.freeDiskBytes())));
                report.append(SettingsMetrics.detail("Relay text / files",size(value.relayMessageBytes())+" / "+size(value.relayFileBytes())));
                report.append(SettingsMetrics.detail("Relay allocation",size(value.relayReservedBytes())));
                report.append(SettingsMetrics.detail("Local transfers",Long.toString(value.localTransfers())));
                report.append(SettingsMetrics.detail("Relay reservations",Long.toString(value.relayReservations())));
            });
            form.button("Refresh usage",refresh);
            form.section("Maintenance");
            Entry age = form.entry("Clean completed copies older than (days)","30",6);
            var all = form.check("Include files not exported to another location",false);
            var confirmClean = form.check("Confirm permanent deletion of matching local copies",false);
            form.button("Clean local file copies",() -> {
                if (!confirmClean.getActive()) { panel.status.setText("Confirm cleanup first."); return; }
                long before;
                try { before = Math.max(0,System.currentTimeMillis()-quantity(age,DAY,36500L*DAY)); }
                catch (RuntimeException e) { form.invalid(); return; }
                boolean include = all.getActive();
                confirmClean.setActive(false);
                panel.stage(() -> files.cleanStorage(before,include,true).completion(),result -> {
                    changed.run();
                    clear(report);
                    report.append(label("Removed "+result.transfers()+" copies. Refresh usage for current totals."));
                    panel.status.setText("Cleanup complete.");
                });
            });
            var confirmOptimize = form.check("Confirm database optimization (requires free disk and no active transfers)",false);
            form.button("Optimize database",() -> {
                if (!confirmOptimize.getActive()) { panel.status.setText("Confirm optimization first."); return; }
                confirmOptimize.setActive(false);
                panel.stage(() -> files.optimizeStorage(true).completion(),result -> {
                    changed.run();
                    clear(report);
                    report.append(label("Database: "+size(result.beforeBytes())+" → "+size(result.afterBytes())));
                    panel.status.setText("Optimization complete.");
                });
            });
            refresh.run();
        });
    }
}
