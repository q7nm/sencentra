package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.quantity;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.copyableLabel;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.function.Consumer;

import org.gnome.gtk.Box;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.config.preferences.NetworkPreferences;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsMetrics;

public final class NetworkSettingsPage {

    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;

    public NetworkSettingsPage(SettingsForm form) {
        this.form = form;
        this.panel = form.panel();
        this.runtime = form.runtime();
    }

    private record ConnectionView(String bind, int port, String host, int connected, int known, int routes,
            boolean lanRunning) {
    }

    private ConnectionView connection() throws Exception {
        return new ConnectionView(runtime.getBindHost(), runtime.getPort(), runtime.getAdvertisedHost(),
                runtime.getConnectedPeerCount(), runtime.getKnownPeerCount(), runtime.getRouteCount(),
                runtime.isLanDiscoveryRunning());
    }

    private record NetworkView(NetworkPreferences preferences, boolean lan, boolean lanRunning, int port, String bind,
            String host, int connected, int known, int routes) {
    }

    public void show() {
        form.page(tr("Network"));
        panel.read(() -> new NetworkView(runtime.getNetworkPreferences(), runtime.isLanDiscoveryEnabled(),
                runtime.isLanDiscoveryRunning(), runtime.getPort(), runtime.getBindHost(), runtime.getAdvertisedHost(),
                runtime.getConnectedPeerCount(), runtime.getKnownPeerCount(), runtime.getRouteCount()), view -> {
                    form.section(tr("Current connection"));
                    form.info(tr("Current listener"));
                    Label listener = copyableLabel(view.bind() + " · TCP " + view.port());
                    form.append(listener);
                    form.info(tr("Advertised addresses"));
                    Label addresses = copyableLabel(view.host());
                    form.append(addresses);
                    Box metrics = new Box(Orientation.HORIZONTAL, 8);
                    metrics.setHomogeneous(true);
                    var connected = new SettingsMetrics.Metric(tr("Connected"));
                    var known = new SettingsMetrics.Metric(tr("Known nodes"));
                    var routes = new SettingsMetrics.Metric(tr("Routes"));
                    connected.set(view.connected());
                    known.set(view.known());
                    routes.set(view.routes());
                    metrics.append(connected.widget());
                    metrics.append(known.widget());
                    metrics.append(routes.widget());
                    form.append(metrics);
                    var lan = form.toggle(tr("Discover nodes on the local network"), view.lan());
                    lan.setSubtitle(view.lanRunning() ? tr("LAN discovery running") : tr("LAN discovery not running"));
                    Label freshness = label(tr("Network statistics unavailable"));
                    freshness.setVisible(false);
                    freshness.addCssClass("dim-label");
                    form.append(freshness);
                    ConnectionView[] previous = { new ConnectionView(view.bind(), view.port(), view.host(),
                            view.connected(), view.known(), view.routes(), view.lanRunning()) };
                    panel.watchValue(metrics, 3000, this::connection, value -> {
                        if (!value.equals(previous[0])) {
                            previous[0] = value;
                            listener.setText(value.bind() + " · TCP " + value.port());
                            addresses.setText(value.host());
                            connected.set(value.connected());
                            known.set(value.known());
                            routes.set(value.routes());
                            lan.setSubtitle(value.lanRunning() ? tr("LAN discovery running") : tr("LAN discovery not running"));
                        }
                        freshness.setVisible(false);
                    }, () -> freshness.setVisible(true));
                    form.applySwitch(lan, enabled -> () -> {
                        runtime.setLanDiscoveryEnabled(enabled);
                        return null;
                    });
                    form.section(tr("Next startup"));
                    form.info(tr("These settings take effect after restart. Explicit launch arguments override them."));
                    var prefs = view.preferences();
                    Entry port = form.entry(tr("TCP port"), Integer.toString(prefs.port()), 5);
                    Entry bind = form.entry(tr("Listen on address (empty = all interfaces)"), prefs.bindHost(), 255);
                    Entry host = form.entry(tr("Advertised host (empty = automatic)"), prefs.advertisedHost(), 255);
                    Consumer<NetworkPreferences> renderFields = value -> {
                        String portText = Integer.toString(value.port());
                        String bindText = value.bindHost() == null ? "" : value.bindHost();
                        String hostText = value.advertisedHost() == null ? "" : value.advertisedHost();
                        if (!portText.equals(port.getText()))
                            port.setText(portText);
                        if (!bindText.equals(bind.getText()))
                            bind.setText(bindText);
                        if (!hostText.equals(host.getText()))
                            host.setText(hostText);
                    };
                    form.primary(tr("Save startup settings"), () -> {
                        NetworkPreferences next;
                        try {
                            next = new NetworkPreferences((int) quantity(port, 1, 65535), bind.getText(),
                                    host.getText());
                        } catch (RuntimeException e) {
                            form.invalid();
                            return;
                        }
                        panel.run(() -> {
                            runtime.setNetworkPreferences(next);
                            return null;
                        }, _ -> {
                            renderFields.accept(next);
                            form.saved(tr("Startup settings saved."));
                            panel.status.setText(tr("Restart Sencentra to apply."));
                        });
                    });
                    form.button(tr("Reset startup settings…"),
                            () -> form.confirm(
                                    tr("Reset saved startup network settings to defaults? Changes apply on restart."),
                                    tr("Reset"), () -> panel.run(() -> {
                                        var defaults = NetworkPreferences.defaults();
                                        runtime.setNetworkPreferences(defaults);
                                        return defaults;
                                    }, defaults -> {
                                        renderFields.accept(defaults);
                                        panel.toast(tr("Defaults saved for next start."));
                                    })));
                });
    }
}
