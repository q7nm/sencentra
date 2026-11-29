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

public final class NetworkSettingsPage {
    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Runnable changed;

    public NetworkSettingsPage(SettingsForm form) {
        this.form=form;this.panel=form.panel();this.runtime=form.runtime();this.changed=form.changed();
    }

    private record NetworkView(NetworkPreferences preferences, boolean lan, boolean lanRunning,
                               int port, String bind, String host, int connected, int known, int routes) {}

    public void show() {
        form.page("Network");
        form.section("Startup recovery");
        form.button("Reset saved startup network settings",() ->
                panel.run(() -> { runtime.setNetworkPreferences(NetworkPreferences.defaults()); return null; },
                        ignored -> { show(); panel.status.setText("Defaults saved for next start."); }));
        panel.run(() -> new NetworkView(runtime.getNetworkPreferences(),runtime.isLanDiscoveryEnabled(),
                runtime.isLanDiscoveryRunning(),runtime.getPort(),runtime.getBindHost(),runtime.getAdvertisedHost(),
                runtime.getConnectedPeerCount(),runtime.getKnownPeerCount(),runtime.getRouteCount()), view -> {
            form.section("Current connection");
            form.info("Current listener");
            form.append(copyableLabel(view.bind()+" · TCP "+view.port()));
            form.info("Advertised addresses");
            form.append(copyableLabel(view.host()));
            form.info(view.connected()+" directly connected · "+view.known()+" known · "+view.routes()+" routes");
            var lan = form.toggle("Discover nodes on the local network",view.lan());
            form.info(view.lanRunning() ? "LAN discovery running" : "LAN discovery not running");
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
