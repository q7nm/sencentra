package io.github.q7nm.sencentra.gui.settings.pages;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;
import io.github.q7nm.sencentra.privacy.PrivacyService;

public final class PrivacySettingsPage {

    private final SettingsForm form;
    private final NodeRuntime runtime;

    public PrivacySettingsPage(SettingsForm form) {
        this.form = form;
        this.runtime = form.runtime();
    }

    public void show() {
        form.page("Privacy");
        form.section("Message privacy");
        var prefs = runtime.getPrivacyPreferences();
        var contacts = form.toggle("Receive messages only from saved contacts", prefs.contactsOnly());
        var read = form.toggle("Send read receipts", prefs.readReceipts());
        var typing = form.toggle("Share typing status", prefs.typing());
        form.info("Disabling receipts does not prevent local unread counts from being updated.");
        form.applySwitch(contacts, value -> () -> {
            var current = runtime.getPrivacyPreferences();
            runtime.configurePrivacy(new PrivacyService.Preferences(value, current.readReceipts(), current.typing()));
            return null;
        });
        form.applySwitch(read, value -> () -> {
            var current = runtime.getPrivacyPreferences();
            runtime.configurePrivacy(new PrivacyService.Preferences(current.contactsOnly(), value, current.typing()));
            return null;
        });
        form.applySwitch(typing, value -> () -> {
            var current = runtime.getPrivacyPreferences();
            runtime.configurePrivacy(
                    new PrivacyService.Preferences(current.contactsOnly(), current.readReceipts(), value));
            return null;
        });
        form.section("Blocked nodes");
        form.button("Blocked nodes…", () -> form.manageIds("Blocked nodes", runtime::getBlockedPeers,
                runtime::setBlocked, this::show, "Block", "Unblock"));
    }
}
