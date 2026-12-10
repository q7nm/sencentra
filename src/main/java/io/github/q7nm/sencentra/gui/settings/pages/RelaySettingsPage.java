package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.MIB;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.quantity;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.size;
import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.units;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.function.Consumer;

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
import io.github.q7nm.sencentra.storage.relay.RelayStorage;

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
            RelayStorage.Capacity capacity) {
    }

    public void show() {
        form.page(tr("Relay and offline storage"));
        panel.read(() -> new RelayView(runtime.getTextRelayPolicy(), runtime.getMaxRelayFileBytes(),
                runtime.getFileRelayBytesPerSecond(), runtime.getRelaySendBytesPerSecond(),
                runtime.getRelayStorageCapacity()), view -> {
                    form.section(tr("Text relay"));
                    var enabled = form.toggle(tr("Relay text messages for other nodes"), view.text().enabled());
                    var contacts = form.toggle(tr("Restrict text relay to contacts"), view.text().contactsOnly());
                    Entry rate = form.entry(tr("Text relay rate (KiB/s; 0 = no additional limit)"),
                            units(view.text().bytesPerSecond(), 1024), 32);
                    form.applySwitch(enabled, value -> () -> {
                        var current = runtime.getTextRelayPolicy();
                        runtime.setTextRelayPolicy(
                                new RelayPolicy.TextPolicy(value, current.contactsOnly(), current.bytesPerSecond()));
                        return null;
                    });
                    form.applySwitch(contacts, value -> () -> {
                        var current = runtime.getTextRelayPolicy();
                        runtime.setTextRelayPolicy(
                                new RelayPolicy.TextPolicy(current.enabled(), value, current.bytesPerSecond()));
                        return null;
                    });
                    form.button(tr("Apply text relay rate"), () -> {
                        long bytes;
                        try {
                            bytes = quantity(rate, 1024, 64 * MIB);
                        } catch (RuntimeException e) {
                            form.invalid();
                            return;
                        }
                        panel.run(() -> {
                            var current = runtime.getTextRelayPolicy();
                            runtime.setTextRelayPolicy(
                                    new RelayPolicy.TextPolicy(current.enabled(), current.contactsOnly(), bytes));
                            return null;
                        }, _ -> form.saved(tr("Text relay rate saved.")));
                    });
                    form.section(tr("File relay"));
                    Entry max = form.entry(tr("Maximum size of each relayed file (MiB; 0 = off)"),
                            units(view.fileLimit(), MIB), 32);
                    form.button(tr("Apply file relay limit"), () -> {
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
                        }, _ -> form.saved(tr("File relay limit saved.")));
                    });
                    Entry relayRate = form.entry(tr("Forwarding rate per peer (KiB/s; total twice this rate)"),
                            units(view.relayRate(), 1024), 32);
                    form.button(tr("Apply forwarding rate"), () -> {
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
                        }, _ -> form.saved(tr("File forwarding rate saved.")));
                    });
                    Entry sendRate = form.entry(tr("Own file send rate through relay (KiB/s)"),
                            units(view.sendRate(), 1024), 32);
                    form.button(tr("Apply relayed send rate"), () -> {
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
                        }, _ -> form.saved(tr("Relayed file send rate saved.")));
                    });
                    form.button(tr("Excluded intermediaries…"), () -> form.manageIds(tr("Excluded intermediaries"),
                            runtime::getAvoidedRelays, runtime::setAvoidedRelay, tr("Exclude"), tr("Allow")));
                    form.section(tr("Offline relay storage"));
                    var capacity = view.capacity();
                    Box report = new Box(Orientation.VERTICAL, 10);
                    form.append(report);
                    Label freshness = new Label(tr("Relay statistics unavailable"));
                    freshness.setVisible(false);
                    freshness.addCssClass("dim-label");
                    form.append(freshness);
                    var totalUsage = new SettingsMetrics.Usage(tr("Total relay quota"), true);
                    var fileUsage = new SettingsMetrics.Usage(tr("File relay quota (included in total)"), true);
                    var available = new SettingsMetrics.Detail(tr("Available for relay"));
                    var availableFiles = new SettingsMetrics.Detail(tr("Available for files"));
                    var reservations = new SettingsMetrics.Detail(tr("Reservations"));
                    var slots = new SettingsMetrics.Detail(tr("Available slots"));
                    report.append(totalUsage.widget());
                    report.append(fileUsage.widget());
                    report.append(available.widget());
                    report.append(availableFiles.widget());
                    report.append(reservations.widget());
                    report.append(slots.widget());
                    Consumer<RelayStorage.Capacity> render = value -> {
                        totalUsage.set(value.allocated(), value.quota());
                        fileUsage.set(value.fileAllocated(), value.fileQuota());
                        available.set(size(value.available()));
                        availableFiles.set(size(value.fileAvailable()));
                        reservations.set(Integer.toString(value.reservations()));
                        slots.set(Integer.toString(value.availableSlots()));
                        freshness.setVisible(false);
                    };
                    render.accept(capacity);
                    panel.watchValue(report, 3000, runtime::getRelayStorageCapacity, render,
                            () -> freshness.setVisible(true));
                    Entry total = form.entry(tr("Total relay quota (MiB)"), units(capacity.quota(), MIB), 32);
                    Entry files = form.entry(tr("File relay quota (MiB; part of total)"), units(capacity.fileQuota(), MIB),
                            32);
                    form.primary(tr("Save relay storage limits"), () -> {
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
                        }, _ -> form.saved(tr("Relay storage limits saved.")));
                    });
                });
    }
}
