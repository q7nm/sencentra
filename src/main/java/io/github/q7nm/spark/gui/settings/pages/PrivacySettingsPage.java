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

public final class PrivacySettingsPage {
    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Runnable changed;

    public PrivacySettingsPage(SettingsForm form) {
        this.form=form;this.panel=form.panel();this.runtime=form.runtime();this.changed=form.changed();
    }

    public void show() {
        form.page("Privacy");
        form.section("Message privacy");
        var prefs = runtime.getPrivacyPreferences();
        var contacts = form.toggle("Receive messages only from saved contacts",prefs.contactsOnly());
        var read = form.toggle("Send read receipts",prefs.readReceipts());
        var typing = form.toggle("Share typing status",prefs.typing());
        form.info("Disabling receipts does not prevent local unread counts from being updated.");
        form.button("Save privacy",() -> {
            var next = new PrivacyService.Preferences(contacts.getActive(),read.getActive(),typing.getActive());
            panel.run(() -> { runtime.configurePrivacy(next); return null; },ignored -> form.saved("Privacy saved."));
        });
        form.section("Blocked nodes");
        form.button("Blocked nodes…",() -> form.manageIds("Blocked nodes",runtime::getBlockedPeers,
                runtime::setBlocked,this::show,"Block","Unblock"));
    }
}
