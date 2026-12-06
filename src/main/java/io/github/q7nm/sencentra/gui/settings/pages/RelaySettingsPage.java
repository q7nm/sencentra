package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.MIB;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.quantity;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.size;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.units;

import org.gnome.gtk.Box;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsMetrics;
import io.github.q7nm.sencentra.routing.RelayPolicy;

public final class RelaySettingsPage {

    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;

    public RelaySettingsPage(SettingsForm form) {
        this.form = form;
        this.panel = form.panel();
        this.runtime = form.runtime();
    }

    private record RelayView(RelayPolicy.TextPolicy text, long fileLimit, long relayRate, long sendRate,
            io.github.q7nm.sencentra.storage.relay.RelayStorage.Capacity capacity) {
    }

    public void show() {
        form.page("Relay and offline storage");
        panel.read(() -> new RelayView(runtime.getTextRelayPolicy(), runtime.getMaxRelayFileBytes(),
                runtime.getFileRelayBytesPerSecond(), runtime.getRelaySendBytesPerSecond(),
                runtime.getRelayStorageCapacity()), view -> {
                    form.section("Text relay");
                    var enabled = form.toggle("Relay text messages for other nodes", view.text().enabled());
                    var contacts = form.toggle("Restrict text relay to contacts", view.text().contactsOnly());
                    Entry rate = form.entry("Text relay rate (KiB/s; 0 = no additional limit)",
                            units(view.text().bytesPerSecond(), 1024), 32);
                    form.primary("Save text relay policy", () -> {
                        RelayPolicy.TextPolicy next;
                        try {
                            next = new RelayPolicy.TextPolicy(enabled.getActive(), contacts.getActive(),
                                    quantity(rate, 1024, 64 * MIB));
                        } catch (RuntimeException e) {
                            form.invalid();
                            return;
                        }
                        panel.run(() -> {
                            runtime.setTextRelayPolicy(next);
                            return null;
                        }, ignored -> form.saved("Text relay policy saved."));
                    });
                    form.section("File relay");
                    Entry max = form.entry("Maximum size of each relayed file (MiB; 0 = off)",
                            units(view.fileLimit(), MIB), 32);
                    form.primary("Save file relay limit", () -> {
                        long bytes;
                        try {
                            bytes = quantity(max, MIB, 1024L * 1024 * MIB);
                        } catch (RuntimeException e) {
                            form.invalid();
                            return;
                        }
                        panel.run(() -> {
                            runtime.setMaxRelayFileBytes(bytes);
                            return null;
                        }, ignored -> form.saved("File relay limit saved."));
                    });
                    Entry relayRate = form.entry("Forwarding rate per peer (KiB/s; total twice this rate)",
                            units(view.relayRate(), 1024), 32);
                    form.primary("Save forwarding rate", () -> {
                        long bytes;
                        try {
                            bytes = NetworkLimits.validateFileRelayRate(
                                    quantity(relayRate, 1024, NetworkLimits.MAX_FILE_RELAY_BYTES_PER_SECOND));
                        } catch (RuntimeException e) {
                            form.invalid();
                            return;
                        }
                        panel.run(() -> {
                            runtime.setFileRelayBytesPerSecond(bytes);
                            return null;
                        }, ignored -> form.saved("File forwarding rate saved."));
                    });
                    Entry sendRate = form.entry("Own file send rate through relay (KiB/s)",
                            units(view.sendRate(), 1024), 32);
                    form.primary("Save relayed send rate", () -> {
                        long bytes;
                        try {
                            bytes = NetworkLimits.validateFileRelayRate(
                                    quantity(sendRate, 1024, NetworkLimits.MAX_FILE_RELAY_BYTES_PER_SECOND));
                        } catch (RuntimeException e) {
                            form.invalid();
                            return;
                        }
                        panel.run(() -> {
                            runtime.setRelaySendBytesPerSecond(bytes);
                            return null;
                        }, ignored -> form.saved("Relayed file send rate saved."));
                    });
                    form.button("Excluded intermediaries…", () -> form.manageIds("Excluded intermediaries",
                            runtime::getAvoidedRelays, runtime::setAvoidedRelay, this::show, "Exclude", "Allow"));
                    form.section("Offline relay storage");
                    var capacity = view.capacity();
                    Box report = new Box(Orientation.VERTICAL, 10);
                    form.append(report);
                    Label freshness = new Label(" ");
                    freshness.addCssClass("dim-label");
                    form.append(freshness);
                    var totalUsage = new SettingsMetrics.Usage("Total relay quota", true);
                    var fileUsage = new SettingsMetrics.Usage("File relay quota (included in total)", true);
                    var available = new SettingsMetrics.Detail("Available for relay");
                    var availableFiles = new SettingsMetrics.Detail("Available for files");
                    var reservations = new SettingsMetrics.Detail("Reservations");
                    var slots = new SettingsMetrics.Detail("Available slots");
                    report.append(totalUsage.widget());
                    report.append(fileUsage.widget());
                    report.append(available.widget());
                    report.append(availableFiles.widget());
                    report.append(reservations.widget());
                    report.append(slots.widget());
                    java.util.function.Consumer<io.github.q7nm.sencentra.storage.relay.RelayStorage.Capacity> render = value -> {
                        totalUsage.set(value.allocated(), value.quota());
                        fileUsage.set(value.fileAllocated(), value.fileQuota());
                        available.set(size(value.available()));
                        availableFiles.set(size(value.fileAvailable()));
                        reservations.set(Integer.toString(value.reservations()));
                        slots.set(Integer.toString(value.availableSlots()));
                        if (!freshness.getText().isBlank())
                            freshness.setText(" ");
                    };
                    render.accept(capacity);
                    panel.watchValue(report, 3000, runtime::getRelayStorageCapacity, render, () -> {
                        if (!"Relay statistics unavailable".equals(freshness.getText()))
                            freshness.setText("Relay statistics unavailable");
                    });
                    Entry total = form.entry("Total relay quota (MiB)", units(capacity.quota(), MIB), 32);
                    Entry files = form.entry("File relay quota (MiB; part of total)", units(capacity.fileQuota(), MIB),
                            32);
                    form.primary("Save relay storage limits", () -> {
                        long overall, file;
                        try {
                            overall = quantity(total, MIB, 1024L * 1024 * MIB);
                            file = quantity(files, MIB, overall);
                        } catch (RuntimeException e) {
                            form.invalid();
                            return;
                        }
                        panel.run(() -> {
                            runtime.setRelayStorageLimits(overall, file);
                            return null;
                        }, ignored -> form.saved("Relay storage limits saved."));
                    });
                });
    }
}
