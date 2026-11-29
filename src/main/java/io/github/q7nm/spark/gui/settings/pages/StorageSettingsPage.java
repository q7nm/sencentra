package io.github.q7nm.spark.gui.settings.pages;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.app.privacy.PrivacyService;
import io.github.q7nm.spark.app.notifications.NotificationPreferences;
import io.github.q7nm.spark.config.NetworkPreferences;
import io.github.q7nm.spark.files.storage.FileStoragePolicy;
import io.github.q7nm.spark.routing.RelayPolicy;
import org.gnome.gtk.*;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;
import io.github.q7nm.spark.gui.settings.widgets.SettingsForm;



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
            Label report = label("Loading storage report…");
            form.append(report);
            Runnable refresh = () -> panel.stage(files::storageReport, value -> report.setText(
                    "Database: "+size(value.databaseBytes())+"\nDatabase sidecars: "+size(value.sidecarBytes())
                    +"\nOther profile data: "+size(value.profileOtherBytes())+"\nFree disk: "+size(value.freeDiskBytes())
                    +"\nReusable database space: "+size(value.reusableDatabaseBytes())+"\nEncrypted history: "+size(value.historyPayloadBytes())
                    +"\nLocal files: "+size(value.localStoredBytes())+" · reserved: "+size(value.localReservedBytes())
                    +"\nRelay text: "+size(value.relayMessageBytes())+" · files: "+size(value.relayFileBytes())
                    +"\nLocal transfers: "+value.localTransfers()+" · relay reservations: "+value.relayReservations()));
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
                    report.setText("Removed "+result.transfers()+" copies. Refresh usage for current totals.");
                    panel.status.setText("Cleanup complete.");
                });
            });
            var confirmOptimize = form.check("Confirm database optimization (requires free disk and no active transfers)",false);
            form.button("Optimize database",() -> {
                if (!confirmOptimize.getActive()) { panel.status.setText("Confirm optimization first."); return; }
                confirmOptimize.setActive(false);
                panel.stage(() -> files.optimizeStorage(true).completion(),result -> {
                    changed.run();
                    report.setText("Database: "+size(result.beforeBytes())+" → "+size(result.afterBytes()));
                    panel.status.setText("Optimization complete.");
                });
            });
            refresh.run();
        });
    }
}
