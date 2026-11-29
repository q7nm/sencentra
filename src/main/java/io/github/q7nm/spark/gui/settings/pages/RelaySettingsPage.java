package io.github.q7nm.spark.gui.settings.pages;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.routing.RelayPolicy;
import org.gnome.gtk.*;
import io.github.q7nm.spark.gui.settings.widgets.SettingsForm;
import io.github.q7nm.spark.gui.settings.widgets.SettingsMetrics;



import static io.github.q7nm.spark.gui.settings.widgets.SettingsForm.*;

public final class RelaySettingsPage {
    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;

    public RelaySettingsPage(SettingsForm form) {
        this.form=form;this.panel=form.panel();this.runtime=form.runtime();
    }

    private record RelayView(RelayPolicy.TextPolicy text, long fileLimit,
                             io.github.q7nm.spark.storage.relay.RelayStorage.Capacity capacity) {}

    public void show() {
        form.page("Relay and offline storage");
        panel.run(() -> new RelayView(runtime.getTextRelayPolicy(),runtime.getMaxRelayFileBytes(),
                runtime.getRelayStorageCapacity()), view -> {
            form.section("Text relay");
            var enabled = form.toggle("Relay text messages for other nodes",view.text().enabled());
            var contacts = form.toggle("Restrict text relay to contacts",view.text().contactsOnly());
            Entry rate = form.entry("Text relay rate (KiB/s; 0 = no additional limit)",units(view.text().bytesPerSecond(),1024),32);
            form.button("Save text relay policy",() -> {
                RelayPolicy.TextPolicy next;
                try { next = new RelayPolicy.TextPolicy(enabled.getActive(),contacts.getActive(),quantity(rate,1024,64*MIB)); }
                catch (RuntimeException e) { form.invalid(); return; }
                panel.run(() -> { runtime.setTextRelayPolicy(next); return null; },ignored -> form.saved("Text relay policy saved."));
            });
            form.section("File relay");
            Entry max = form.entry("Maximum size of each relayed file (MiB; 0 = off)",units(view.fileLimit(),MIB),32);
            form.button("Save file relay limit",() -> {
                long bytes;
                try { bytes = quantity(max,MIB,1024L*1024*MIB); }
                catch (RuntimeException e) { form.invalid(); return; }
                panel.run(() -> { runtime.setMaxRelayFileBytes(bytes); return null; },ignored -> form.saved("File relay limit saved."));
            });
            form.button("Excluded intermediaries…",() -> form.manageIds("Excluded intermediaries",runtime::getAvoidedRelays,
                    runtime::setAvoidedRelay,this::show,"Exclude","Allow"));
            form.section("Offline relay storage");
            var capacity = view.capacity();
            Box report=new Box(Orientation.VERTICAL,10);
            form.append(report);
            Label freshness=new Label("");
            form.append(freshness);
            io.github.q7nm.spark.storage.relay.RelayStorage.Capacity[] previous={null};
            java.util.function.Consumer<io.github.q7nm.spark.storage.relay.RelayStorage.Capacity> render=value->{
                if(!value.equals(previous[0])) {
                    previous[0]=value;
                    io.github.q7nm.spark.gui.widgets.GtkWidgets.clear(report);
                    report.append(SettingsMetrics.usage("Total relay quota",value.allocated(),value.quota()));
                    report.append(SettingsMetrics.usage("File relay quota (included in total)",value.fileAllocated(),value.fileQuota()));
                    report.append(SettingsMetrics.detail("Available for relay",size(value.available())));
                    report.append(SettingsMetrics.detail("Available for files",size(value.fileAvailable())));
                    report.append(SettingsMetrics.detail("Reservations",Integer.toString(value.reservations())));
                    report.append(SettingsMetrics.detail("Available slots",Integer.toString(value.availableSlots())));
                }
                freshness.setText("Updates automatically every 3 seconds");
            };
            render.accept(capacity);
            panel.watchValue(report,3000,runtime::getRelayStorageCapacity,render,
                    ()->freshness.setText("Relay statistics unavailable; retrying automatically"));
            Entry total = form.entry("Total relay quota (MiB)",units(capacity.quota(),MIB),32);
            Entry files = form.entry("File relay quota (MiB; part of total)",units(capacity.fileQuota(),MIB),32);
            form.button("Save relay storage limits",() -> {
                long overall, file;
                try {
                    overall = quantity(total,MIB,1024L*1024*MIB);
                    file = quantity(files,MIB,overall);
                } catch (RuntimeException e) { form.invalid(); return; }
                panel.run(() -> { runtime.setRelayStorageLimits(overall,file); return null; },ignored -> form.saved("Relay storage limits saved."));
            });
        });
    }
}
