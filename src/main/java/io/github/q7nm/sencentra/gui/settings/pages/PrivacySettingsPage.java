package io.github.q7nm.sencentra.gui.settings.pages;

import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.privacy.PrivacyService;
import io.github.q7nm.sencentra.gui.settings.widgets.SettingsForm;

public final class PrivacySettingsPage {

    private final SettingsForm form;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;

    public PrivacySettingsPage(SettingsForm form) {
        this.form = form;
        this.panel = form.panel();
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
        form.primary("Save privacy", () -> {
            var next = new PrivacyService.Preferences(contacts.getActive(), read.getActive(), typing.getActive());
            panel.run(() -> {
                runtime.configurePrivacy(next);
                return null;
            }, ignored -> form.saved("Privacy saved."));
        });
        form.section("Blocked nodes");
        form.button("Blocked nodes…", () -> form.manageIds("Blocked nodes", runtime::getBlockedPeers,
                runtime::setBlocked, this::show, "Block", "Unblock"));
    }
}
