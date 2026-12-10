package io.github.q7nm.sencentra.gui.settings.pages;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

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
        form.page(tr("Privacy"));
        form.section(tr("Message privacy"));
        var prefs = runtime.getPrivacyPreferences();
        var contacts = form.toggle(tr("Receive messages only from saved contacts"), prefs.contactsOnly());
        var read = form.toggle(tr("Send read receipts"), prefs.readReceipts());
        var typing = form.toggle(tr("Share typing status"), prefs.typing());
        form.info(tr("Disabling receipts does not prevent local unread counts from being updated."));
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
        form.section(tr("Blocked nodes"));
        form.button(tr("Blocked nodes…"), () -> form.manageIds(tr("Blocked nodes"), runtime::getBlockedPeers,
                runtime::setBlocked, tr("Block"), tr("Unblock")));
    }
}
