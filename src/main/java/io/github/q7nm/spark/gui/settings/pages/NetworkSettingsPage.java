package io.github.q7nm.spark.gui.settings.pages;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.config.NetworkPreferences;
import org.gnome.gtk.*;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;
import io.github.q7nm.spark.gui.settings.widgets.SettingsForm;
import io.github.q7nm.spark.gui.settings.widgets.SettingsMetrics;



import static io.github.q7nm.spark.gui.settings.widgets.SettingsForm.*;

public final class NetworkSettingsPage {
    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Runnable changed;

    public NetworkSettingsPage(SettingsForm form) {
        this.form=form;this.panel=form.panel();this.runtime=form.runtime();this.changed=form.changed();
    }

    private record ConnectionView(String bind,int port,String host,int connected,int known,int routes,boolean lanRunning) {}

    private ConnectionView connection() throws Exception {
        return new ConnectionView(runtime.getBindHost(),runtime.getPort(),runtime.getAdvertisedHost(),
                runtime.getConnectedPeerCount(),runtime.getKnownPeerCount(),runtime.getRouteCount(),runtime.isLanDiscoveryRunning());
    }

    private record NetworkView(NetworkPreferences preferences, boolean lan, boolean lanRunning,
                               int port, String bind, String host, int connected, int known, int routes) {}

    public void show() {
        form.page("Network");
        form.section("Startup recovery");
        form.button("Reset saved startup network settings",() ->
                form.confirm("Reset saved startup network settings to defaults? Changes apply on restart.","Reset",()->
                        panel.run(() -> { runtime.setNetworkPreferences(NetworkPreferences.defaults()); return null; },
                                ignored -> { show(); panel.status.setText("Defaults saved for next start."); })));
        panel.run(() -> new NetworkView(runtime.getNetworkPreferences(),runtime.isLanDiscoveryEnabled(),
                runtime.isLanDiscoveryRunning(),runtime.getPort(),runtime.getBindHost(),runtime.getAdvertisedHost(),
                runtime.getConnectedPeerCount(),runtime.getKnownPeerCount(),runtime.getRouteCount()), view -> {
            form.section("Current connection");
            form.info("Current listener");
            Label listener=copyableLabel(view.bind()+" · TCP "+view.port());
            form.append(listener);
            form.info("Advertised addresses");
            Label addresses=copyableLabel(view.host());
            form.append(addresses);
            Box metrics=new Box(Orientation.HORIZONTAL,8);
            metrics.setHomogeneous(true);
            metrics.append(SettingsMetrics.metric("Connected",view.connected()));
            metrics.append(SettingsMetrics.metric("Known nodes",view.known()));
            metrics.append(SettingsMetrics.metric("Routes",view.routes()));
            form.append(metrics);
            var lan = form.toggle("Discover nodes on the local network",view.lan());
            Label discovery=label(view.lanRunning() ? "LAN discovery running" : "LAN discovery not running");
            form.append(discovery);
            Label freshness=label("Updates automatically every 3 seconds");
            freshness.addCssClass("dim-label");
            form.append(freshness);
            ConnectionView[] previous={new ConnectionView(view.bind(),view.port(),view.host(),view.connected(),view.known(),view.routes(),view.lanRunning())};
            panel.watchValue(metrics,3000,this::connection,value->{
                if(!value.equals(previous[0])) {
                    previous[0]=value;
                    listener.setText(value.bind()+" · TCP "+value.port());
                    addresses.setText(value.host());
                    clear(metrics);
                    metrics.append(SettingsMetrics.metric("Connected",value.connected()));
                    metrics.append(SettingsMetrics.metric("Known nodes",value.known()));
                    metrics.append(SettingsMetrics.metric("Routes",value.routes()));
                    discovery.setText(value.lanRunning()?"LAN discovery running":"LAN discovery not running");
                }
                freshness.setText("Updates automatically every 3 seconds");
            },()->freshness.setText("Network statistics unavailable; retrying automatically"));
            form.button("Apply LAN discovery",() -> {
                boolean enabled = lan.getActive();
                panel.run(() -> { runtime.setLanDiscoveryEnabled(enabled); return null; },
                        ignored -> { show(); changed.run(); });
            });
            form.section("Next startup");
            form.info("These settings take effect after restart. Explicit launch arguments override them.");
            var prefs = view.preferences();
            Entry port = form.entry("TCP port",Integer.toString(prefs.port()),5);
            Entry bind = form.entry("Listen on address (empty = all interfaces)",prefs.bindHost(),255);
            Entry host = form.entry("Advertised host (empty = automatic)",prefs.advertisedHost(),255);
            form.button("Save startup settings",() -> {
                NetworkPreferences next;
                try { next = new NetworkPreferences((int)quantity(port,1,65535),bind.getText(),host.getText()); }
                catch (RuntimeException e) { form.invalid(); return; }
                panel.run(() -> { runtime.setNetworkPreferences(next); return null; },
                        ignored -> form.saved("Saved. Restart SPARK to apply."));
            });
        });
    }
}
