package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm.quantity;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.copyableLabel;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.gnome.gtk.Box;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.config.NetworkPreferences;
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
        form.page("Network");
        form.section("Startup recovery");
        Consumer<NetworkPreferences> resetFields = defaults -> show();
        var reset = new AtomicReference<>(resetFields);
        form.button("Reset saved startup network settings",
                () -> form.confirm("Reset saved startup network settings to defaults? Changes apply on restart.",
                        "Reset", () -> panel.run(() -> {
                            var defaults = NetworkPreferences.defaults();
                            runtime.setNetworkPreferences(defaults);
                            return defaults;
                        }, defaults -> {
                            reset.get().accept(defaults);
                            panel.toast("Defaults saved for next start.");
                        })));
        panel.read(() -> new NetworkView(runtime.getNetworkPreferences(), runtime.isLanDiscoveryEnabled(),
                runtime.isLanDiscoveryRunning(), runtime.getPort(), runtime.getBindHost(), runtime.getAdvertisedHost(),
                runtime.getConnectedPeerCount(), runtime.getKnownPeerCount(), runtime.getRouteCount()), view -> {
                    form.section("Current connection");
                    form.info("Current listener");
                    Label listener = copyableLabel(view.bind() + " · TCP " + view.port());
                    form.append(listener);
                    form.info("Advertised addresses");
                    Label addresses = copyableLabel(view.host());
                    form.append(addresses);
                    Box metrics = new Box(Orientation.HORIZONTAL, 8);
                    metrics.setHomogeneous(true);
                    var connected = new SettingsMetrics.Metric("Connected");
                    var known = new SettingsMetrics.Metric("Known nodes");
                    var routes = new SettingsMetrics.Metric("Routes");
                    connected.set(view.connected());
                    known.set(view.known());
                    routes.set(view.routes());
                    metrics.append(connected.widget());
                    metrics.append(known.widget());
                    metrics.append(routes.widget());
                    form.append(metrics);
                    var lan = form.toggle("Discover nodes on the local network", view.lan());
                    Label discovery = label(view.lanRunning() ? "LAN discovery running" : "LAN discovery not running");
                    form.append(discovery);
                    Label freshness = label(" ");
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
                            discovery.setText(
                                    value.lanRunning() ? "LAN discovery running" : "LAN discovery not running");
                        }
                        if (!freshness.getText().isBlank())
                            freshness.setText(" ");
                    }, () -> {
                        if (!"Network statistics unavailable".equals(freshness.getText()))
                            freshness.setText("Network statistics unavailable");
                    });
                    form.primary("Apply LAN discovery", () -> {
                        boolean enabled = lan.getActive();
                        panel.run(() -> {
                            runtime.setLanDiscoveryEnabled(enabled);
                            return null;
                        }, ignored -> form.saved("LAN discovery settings saved."));
                    });
                    form.section("Next startup");
                    form.info("These settings take effect after restart. Explicit launch arguments override them.");
                    var prefs = view.preferences();
                    Entry port = form.entry("TCP port", Integer.toString(prefs.port()), 5);
                    Entry bind = form.entry("Listen on address (empty = all interfaces)", prefs.bindHost(), 255);
                    Entry host = form.entry("Advertised host (empty = automatic)", prefs.advertisedHost(), 255);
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
                    reset.set(renderFields);
                    form.primary("Save startup settings", () -> {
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
                        }, ignored -> {
                            renderFields.accept(next);
                            form.saved("Startup settings saved.");
                            panel.status.setText("Restart Sencentra to apply.");
                        });
                    });
                });
    }
}
