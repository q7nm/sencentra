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
            form.section("Storage usage");
            Box report=new Box(Orientation.VERTICAL,10);
            report.append(label("Loading storage report…"));
            form.append(report);
            Label freshness=label("Updating automatically");
            freshness.addCssClass("dim-label");
            form.append(freshness);
            io.github.q7nm.spark.storage.StorageMaintenance.Report[] previous={null};
            panel.watch(report,5000,files::storageReport,value->{
                if(!value.equals(previous[0])) {
                    previous[0]=value;
                    clear(report);
                    report.append(SettingsMetrics.usage("Allocated local quota",value.localReservedBytes(),value.localQuotaBytes()));
                    report.append(SettingsMetrics.usage("Stored local files / quota",value.localStoredBytes(),value.localQuotaBytes()));
                    report.append(SettingsMetrics.usage("Outstanding reservations / quota",Math.max(0,value.localReservedBytes()-value.localStoredBytes()),value.localQuotaBytes()));
                    report.append(SettingsMetrics.usage("Reusable database space",value.reusableDatabaseBytes(),value.databaseBytes(),false));
                    report.append(SettingsMetrics.detail("Database",size(value.databaseBytes())));
                    report.append(SettingsMetrics.detail("Database sidecars",size(value.sidecarBytes())));
                    report.append(SettingsMetrics.detail("Encrypted history",size(value.historyPayloadBytes())));
                    report.append(SettingsMetrics.detail("Other profile data",size(value.profileOtherBytes())));
                    report.append(SettingsMetrics.detail("Free disk",size(value.freeDiskBytes())));
                    report.append(SettingsMetrics.detail("Relay text / files",size(value.relayMessageBytes())+" / "+size(value.relayFileBytes())));
                    report.append(SettingsMetrics.detail("Relay allocation",size(value.relayReservedBytes())));
                    report.append(SettingsMetrics.detail("Local transfers",Long.toString(value.localTransfers())));
                    report.append(SettingsMetrics.detail("Relay reservations",Long.toString(value.relayReservations())));
                }
                freshness.setText("Updates automatically every 5 seconds");
            },()->freshness.setText("Storage statistics unavailable; retrying automatically"));
            form.section("File retention and quotas");
            Entry accept = form.entry("Automatically accept files from contacts up to (MiB; 0 = off)",units(policy.autoAcceptBytes(),MIB),32);
            Entry quota = form.entry("Local encrypted file quota (MiB)",units(policy.quotaBytes(),MIB),32);
            Entry retention = form.entry("Keep completed files (days; 0 = indefinitely)",
                    policy.retentionMillis()%DAY==0 ? Long.toString(policy.retentionMillis()/DAY)
                            : "",8);
            form.button("Save file storage policy",() -> {
                FileStoragePolicy next;
                try {
                    long duration = quantity(retention,DAY,365L*DAY);
                    next = new FileStoragePolicy(quantity(accept,MIB,1024*MIB),quantity(quota,MIB,FileStoragePolicy.MAX_QUOTA),duration);
                } catch (RuntimeException e) { form.invalid(); return; }
                Runnable save=()->panel.stage(() -> files.setPolicy(next).completion(),ignored -> { show(); changed.run(); });
                if(next.retentionMillis()>0&&next.retentionMillis()!=policy.retentionMillis())
                    form.confirm("Changing automatic retention can permanently remove old local file copies, including copies not exported elsewhere. Continue?","Save policy",save);
                else save.run();
            });
            form.section("Maintenance");
            Entry age = form.entry("Clean completed copies older than (days)","30",6);
            var all = form.check("Include files not exported to another location",false);
            form.button("Clean local file copies",() -> {
                long before;
                try { before = Math.max(0,System.currentTimeMillis()-quantity(age,DAY,36500L*DAY)); }
                catch (RuntimeException e) { form.invalid(); return; }
                boolean include = all.getActive();
                form.confirm(include?"Permanently remove matching completed local copies, including files not exported elsewhere?":"Permanently remove matching exported local copies?","Clean copies",()->
                        panel.stage(() -> files.cleanStorage(before,include,true).completion(),result -> {
                            changed.run();
                            panel.status.setText("Removed "+result.transfers()+" copies.");
                        }));
            });
            form.button("Optimize database",() -> {
                form.confirm("Optimize the database? Requires free disk space and no active file transfers.","Optimize",()->
                        panel.stage(() -> files.optimizeStorage(true).completion(),result -> {
                            changed.run();
                            panel.status.setText("Database: "+size(result.beforeBytes())+" → "+size(result.afterBytes()));
                        }));
            });
        });
    }
}
