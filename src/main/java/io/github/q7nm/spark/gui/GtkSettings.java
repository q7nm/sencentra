package io.github.q7nm.spark.gui;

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
import static io.github.q7nm.spark.gui.GtkPanels.*;

final class GtkSettings {
    private static final long MIB = 1024L * 1024;
    private static final long DAY = 86_400_000L;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Runnable changed;
    private final Box body;

    GtkSettings(GtkPanels.Panel panel, NodeRuntime runtime, Runnable changed) {
        this.panel = panel;
        this.runtime = runtime;
        this.changed = changed;
        this.body = panel.body;
    }

    void show() {
        clear(body);
        panel.status.setText("");
        heading("Settings");
        button(body,"Network",this::network);
        button(body,"Privacy",this::privacy);
        button(body,"Relay and offline storage",this::relay);
        button(body,"Local storage",this::storage);
        button(body,"Notifications",this::notifications);
        button(body,"Security",this::security);
        button(body,"Backups",() -> new GtkBackupSettings(panel,runtime,this::show).show());
    }

    private void section(String title) {
        clear(body);
        panel.status.setText("");
        button(body,"‹ Settings",this::show);
        heading(title);
    }

    private void heading(String title) {
        Label header = label(title);
        header.addCssClass("title-2");
        body.append(header);
    }

    private void info(String text) { body.append(label(text)); }

    private static CheckButton check(Box box, String text, boolean value) {
        var control = new CheckButton();
        control.setLabel(text);
        control.setActive(value);
        box.append(control);
        return control;
    }

    private static long quantity(Entry input, long multiplier, long maximum) {
        String text = input.getText().strip();
        if (!text.matches("[0-9]{1,16}(\\.[0-9]{1,24})?")) throw new IllegalArgumentException("Invalid number");
        long value = new BigDecimal(text).multiply(BigDecimal.valueOf(multiplier)).longValueExact();
        if (value < 0 || value > maximum) throw new IllegalArgumentException("Outside supported range");
        return value;
    }

    private static String units(long bytes, long multiplier) {
        return BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(multiplier)).stripTrailingZeros().toPlainString();
    }

    private static String size(long bytes) {
        return String.format(Locale.ROOT,"%.2f MiB",bytes / (double) MIB);
    }

    private void invalid() { panel.status.setText("Invalid value. Check units and limits."); }

    private void saved(String text) {
        changed.run();
        panel.status.setText(text);
    }

    private record NetworkView(NetworkPreferences preferences, boolean lan, boolean lanRunning,
                               int port, String bind, String host, int connected, int known, int routes) {}

    private void network() {
        section("Network");
        button(body,"Reset saved startup network settings",() ->
                panel.run(() -> { runtime.setNetworkPreferences(NetworkPreferences.defaults()); return null; },
                        ignored -> { network(); panel.status.setText("Defaults saved for next start."); }));
        panel.run(() -> new NetworkView(runtime.getNetworkPreferences(),runtime.isLanDiscoveryEnabled(),
                runtime.isLanDiscoveryRunning(),runtime.getPort(),runtime.getBindHost(),runtime.getAdvertisedHost(),
                runtime.getConnectedPeerCount(),runtime.getKnownPeerCount(),runtime.getRouteCount()), view -> {
            info("Current listener");
            body.append(copyableLabel(view.bind()+" · TCP "+view.port()));
            info("Advertised addresses");
            body.append(copyableLabel(view.host()));
            info(view.connected()+" directly connected · "+view.known()+" known · "+view.routes()+" routes");
            var lan = check(body,"Discover nodes on the local network",view.lan());
            info(view.lanRunning() ? "LAN discovery running" : "LAN discovery not running");
            button(body,"Apply LAN discovery",() -> {
                boolean enabled = lan.getActive();
                panel.run(() -> { runtime.setLanDiscoveryEnabled(enabled); return null; },
                        ignored -> { network(); changed.run(); });
            });
            heading("Next startup");
            info("These settings take effect after restart. Explicit launch arguments override them.");
            var prefs = view.preferences();
            Entry port = entry(body,"TCP port",Integer.toString(prefs.port()),5);
            Entry bind = entry(body,"Listen on address (empty = all interfaces)",prefs.bindHost(),255);
            Entry host = entry(body,"Advertised host (empty = automatic)",prefs.advertisedHost(),255);
            button(body,"Save startup settings",() -> {
                NetworkPreferences next;
                try { next = new NetworkPreferences((int)quantity(port,1,65535),bind.getText(),host.getText()); }
                catch (RuntimeException e) { invalid(); return; }
                panel.run(() -> { runtime.setNetworkPreferences(next); return null; },
                        ignored -> saved("Saved. Restart SPARK to apply."));
            });
        });
    }

    private void privacy() {
        section("Privacy");
        var prefs = runtime.getPrivacyPreferences();
        var contacts = check(body,"Receive messages only from saved contacts",prefs.contactsOnly());
        var read = check(body,"Send read receipts",prefs.readReceipts());
        var typing = check(body,"Share typing status",prefs.typing());
        info("Disabling receipts does not prevent local unread counts from being updated.");
        button(body,"Save privacy",() -> {
            var next = new PrivacyService.Preferences(contacts.getActive(),read.getActive(),typing.getActive());
            panel.run(() -> { runtime.configurePrivacy(next); return null; },ignored -> saved("Privacy saved."));
        });
        button(body,"Blocked nodes…",() -> manageIds("Blocked nodes",runtime::getBlockedPeers,
                runtime::setBlocked,this::privacy,"Block","Unblock"));
    }

    private record RelayView(RelayPolicy.TextPolicy text, long fileLimit,
                             io.github.q7nm.spark.storage.relay.RelayStorage.Capacity capacity) {}

    private void relay() {
        section("Relay and offline storage");
        panel.run(() -> new RelayView(runtime.getTextRelayPolicy(),runtime.getMaxRelayFileBytes(),
                runtime.getRelayStorageCapacity()), view -> {
            heading("Text relay");
            var enabled = check(body,"Relay text messages for other nodes",view.text().enabled());
            var contacts = check(body,"Restrict text relay to contacts",view.text().contactsOnly());
            Entry rate = entry(body,"Text relay rate (KiB/s; 0 = no additional limit)",units(view.text().bytesPerSecond(),1024),32);
            button(body,"Save text relay policy",() -> {
                RelayPolicy.TextPolicy next;
                try { next = new RelayPolicy.TextPolicy(enabled.getActive(),contacts.getActive(),quantity(rate,1024,64*MIB)); }
                catch (RuntimeException e) { invalid(); return; }
                panel.run(() -> { runtime.setTextRelayPolicy(next); return null; },ignored -> saved("Text relay policy saved."));
            });
            heading("File relay");
            Entry max = entry(body,"Maximum size of each relayed file (MiB; 0 = off)",units(view.fileLimit(),MIB),32);
            button(body,"Save file relay limit",() -> {
                long bytes;
                try { bytes = quantity(max,MIB,1024L*1024*MIB); }
                catch (RuntimeException e) { invalid(); return; }
                panel.run(() -> { runtime.setMaxRelayFileBytes(bytes); return null; },ignored -> saved("File relay limit saved."));
            });
            button(body,"Excluded intermediaries…",() -> manageIds("Excluded intermediaries",runtime::getAvoidedRelays,
                    runtime::setAvoidedRelay,this::relay,"Exclude","Allow"));
            heading("Offline relay storage");
            var capacity = view.capacity();
            info("Allocated: "+size(capacity.allocated())+" · file allocation: "+size(capacity.fileAllocated()));
            info("Available: "+size(capacity.available())+" · file available: "+size(capacity.fileAvailable()));
            Entry total = entry(body,"Total relay quota (MiB)",units(capacity.quota(),MIB),32);
            Entry files = entry(body,"File relay quota (MiB; part of total)",units(capacity.fileQuota(),MIB),32);
            button(body,"Save relay storage limits",() -> {
                long overall, file;
                try {
                    overall = quantity(total,MIB,1024L*1024*MIB);
                    file = quantity(files,MIB,overall);
                } catch (RuntimeException e) { invalid(); return; }
                panel.run(() -> { runtime.setRelayStorageLimits(overall,file); return null; },ignored -> saved("Relay storage limits saved."));
            });
        });
    }

    @FunctionalInterface
    private interface IdChange { void set(String id, boolean enabled) throws Exception; }

    private void manageIds(String title, Supplier<Set<String>> source, IdChange change,
                           Runnable back, String add, String remove) {
        section(title);
        button(body,"‹ Previous section",back);
        Entry id = entry(body,"Full Node ID","",128);
        button(body,add,() -> {
            String peer = id.getText().strip().toLowerCase(Locale.ROOT);
            if (!peer.matches("[0-9a-f]{64}") || peer.equals(runtime.getNodeId())) { invalid(); return; }
            panel.run(() -> { change.set(peer,true); return null; },
                    ignored -> { changed.run(); manageIds(title,source,change,back,add,remove); });
        });
        List<String> ids = source.get().stream().sorted().toList();
        info(ids.size()+" nodes");
        Box list = new Box(Orientation.VERTICAL,6);
        body.append(list);
        int[] offset = {0};
        Button previous = Button.withLabel("Previous");
        Button next = Button.withLabel("Next");
        Runnable render = () -> {
            clear(list);
            int end = Math.min(ids.size(),offset[0]+30);
            for (String peer : ids.subList(offset[0],end)) {
                list.append(copyableLabel(peer));
                button(list,remove,() -> panel.run(() -> { change.set(peer,false); return null; },
                        ignored -> { changed.run(); manageIds(title,source,change,back,add,remove); }));
            }
            previous.setSensitive(offset[0]>0);
            next.setSensitive(end<ids.size());
        };
        Box pages = new Box(Orientation.HORIZONTAL,6);
        pages.append(previous); pages.append(next); body.append(pages);
        previous.onClicked(() -> { offset[0]=Math.max(0,offset[0]-30);render.run(); });
        next.onClicked(() -> { offset[0]+=30;render.run(); });
        render.run();
    }

    private void storage() {
        section("Local storage");
        var files = runtime.getFileOperations();
        panel.stage(files::policyAsync, policy -> {
            Entry accept = entry(body,"Automatically accept files from contacts up to (MiB; 0 = off)",units(policy.autoAcceptBytes(),MIB),32);
            Entry quota = entry(body,"Local encrypted file quota (MiB)",units(policy.quotaBytes(),MIB),32);
            Entry retention = entry(body,"Keep completed files (days; 0 = indefinitely)",
                    policy.retentionMillis()%DAY==0 ? Long.toString(policy.retentionMillis()/DAY)
                            : "",8);
            var acknowledged = check(body,"I understand retention may remove old unexported copies",false);
            button(body,"Save file storage policy",() -> {
                FileStoragePolicy next;
                try {
                    long duration = quantity(retention,DAY,365L*DAY);
                    if (duration>0 && duration!=policy.retentionMillis() && !acknowledged.getActive()) {
                        panel.status.setText("Confirm automatic deletion before enabling or changing retention.");
                        return;
                    }
                    next = new FileStoragePolicy(quantity(accept,MIB,1024*MIB),quantity(quota,MIB,FileStoragePolicy.MAX_QUOTA),duration);
                } catch (RuntimeException e) { invalid(); return; }
                panel.stage(() -> files.setPolicy(next).completion(),ignored -> { storage(); changed.run(); });
            });
            heading("Storage usage");
            Label report = label("Loading storage report…");
            body.append(report);
            Runnable refresh = () -> panel.stage(files::storageReport, value -> report.setText(
                    "Database: "+size(value.databaseBytes())+"\nDatabase sidecars: "+size(value.sidecarBytes())
                    +"\nOther profile data: "+size(value.profileOtherBytes())+"\nFree disk: "+size(value.freeDiskBytes())
                    +"\nReusable database space: "+size(value.reusableDatabaseBytes())+"\nEncrypted history: "+size(value.historyPayloadBytes())
                    +"\nLocal files: "+size(value.localStoredBytes())+" · reserved: "+size(value.localReservedBytes())
                    +"\nRelay text: "+size(value.relayMessageBytes())+" · files: "+size(value.relayFileBytes())
                    +"\nLocal transfers: "+value.localTransfers()+" · relay reservations: "+value.relayReservations()));
            button(body,"Refresh usage",refresh);
            heading("Maintenance");
            Entry age = entry(body,"Clean completed copies older than (days)","30",6);
            var all = check(body,"Include files not exported to another location",false);
            var confirmClean = check(body,"Confirm permanent deletion of matching local copies",false);
            button(body,"Clean local file copies",() -> {
                if (!confirmClean.getActive()) { panel.status.setText("Confirm cleanup first."); return; }
                long before;
                try { before = Math.max(0,System.currentTimeMillis()-quantity(age,DAY,36500L*DAY)); }
                catch (RuntimeException e) { invalid(); return; }
                boolean include = all.getActive();
                confirmClean.setActive(false);
                panel.stage(() -> files.cleanStorage(before,include,true).completion(),result -> {
                    changed.run();
                    report.setText("Removed "+result.transfers()+" copies. Refresh usage for current totals.");
                    panel.status.setText("Cleanup complete.");
                });
            });
            var confirmOptimize = check(body,"Confirm database optimization (requires free disk and no active transfers)",false);
            button(body,"Optimize database",() -> {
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

    private void notifications() {
        section("Notifications");
        var service = runtime.getNotificationService();
        var prefs = service.preferences();
        var enabled = check(body,"Enable notifications",prefs.enabled());
        var messages = check(body,"New messages",prefs.messageAlerts());
        var files = check(body,"Incoming file offers",prefs.fileAlerts());
        var previews = check(body,"Show message previews (may expose text on screen)",prefs.previews());
        var sound = check(body,"Play notification sound",prefs.sound());
        info("These preferences are saved now. Native desktop notifications and sound are connected in the notifications stage.");
        button(body,"Save notifications",() -> {
            var next = new NotificationPreferences(enabled.getActive(),messages.getActive(),files.getActive(),previews.getActive(),sound.getActive());
            panel.run(() -> { service.configure(next); return null; },ignored -> saved("Notification preferences saved."));
        });
        button(body,"Muted conversations…",() -> manageIds("Muted conversations",service::mutedPeers,service::setMuted,
                this::notifications,"Mute","Unmute"));
    }

    private void security() {
        section("Security");
        info("Change the master password used to unlock your local encrypted profile. Identity and history remain unchanged.");
        body.append(label("Current password"));
        PasswordEntry current = new PasswordEntry(); body.append(current);
        body.append(label("New password (at least 8 characters)"));
        PasswordEntry next = new PasswordEntry(); body.append(next);
        body.append(label("Repeat new password"));
        PasswordEntry repeat = new PasswordEntry(); body.append(repeat);
        button(body,"Change master password",() -> {
            if (panel.busy || panel.closed) return;
            char[] oldSecret = current.getText().toCharArray(), newSecret = next.getText().toCharArray(),
                    repeated = repeat.getText().toCharArray();
            current.setText(""); next.setText(""); repeat.setText("");
            boolean matches = newSecret.length>=8 && Arrays.equals(newSecret,repeated);
            Arrays.fill(repeated,'\0');
            Runnable wipe = () -> { Arrays.fill(oldSecret,'\0'); Arrays.fill(newSecret,'\0'); };
            if (!matches) { wipe.run();panel.status.setText("Passwords must match and contain at least 8 characters.");return; }
            panel.stage(() -> {
                try { runtime.changeMasterPassword(oldSecret,newSecret); return CompletableFuture.completedFuture(null); }
                catch (Exception e) { return CompletableFuture.failedFuture(e); }
            },ignored -> saved("Master password changed."),wipe);
        });
    }
}
