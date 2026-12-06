package io.github.q7nm.sencentra.app.privacy;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.storage.SettingsStorage;
import io.github.q7nm.sencentra.storage.directory.ContactStorage;

public final class PrivacyService {

    public record Preferences(boolean contactsOnly, boolean readReceipts, boolean typing) {

        public static Preferences defaults() {
            return new Preferences(false, true, true);
        }
    }

    private static final String POLICY = "privacy_policy", PREFIX = "privacy_blocked_";
    private final String localId;
    private final SettingsStorage settings;
    private final ContactStorage contacts;
    private volatile Preferences preferences;
    private volatile Set<String> blocked;

    public PrivacyService(String localId, SettingsStorage settings, ContactStorage contacts) throws SQLException {
        this.localId = Objects.requireNonNull(localId);
        this.settings = Objects.requireNonNull(settings);
        this.contacts = Objects.requireNonNull(contacts);
        var values = settings.findAllSettings();
        String policy = values.get(POLICY);
        preferences = policy == null ? Preferences.defaults()
                : policy.matches("1:[01]{3}")
                        ? new Preferences(policy.charAt(2) == '1', policy.charAt(3) == '1', policy.charAt(4) == '1')
                        : new Preferences(true, false, false);
        var ids = new HashSet<String>();
        values.forEach((key, value) -> {
            if (key.startsWith(PREFIX) && "true".equals(value)) {
                String peer = key.substring(PREFIX.length());
                if (valid(peer))
                    ids.add(peer);
            }
        });
        blocked = Set.copyOf(ids);
    }

    public Preferences preferences() {
        return preferences;
    }

    public Set<String> blockedPeers() {
        return blocked;
    }

    public boolean isBlocked(String peer) {
        return peer != null && blocked.contains(peer);
    }

    public boolean readAllowed(String peer) {
        return preferences.readReceipts() && !isBlocked(peer);
    }

    public boolean typingAllowed(String peer) {
        return preferences.typing() && !isBlocked(peer);
    }

    public boolean incomingAllowed(String peer) {
        if (!valid(peer) || isBlocked(peer))
            return false;
        if (!preferences.contactsOnly())
            return true;
        try {
            return contacts.find(peer).isPresent();
        } catch (SQLException e) {
            return false;
        }
    }

    public synchronized void configure(Preferences next) throws SQLException {
        Objects.requireNonNull(next);
        settings.saveSetting(POLICY, "1:" + (next.contactsOnly() ? "1" : "0") + (next.readReceipts() ? "1" : "0")
                + (next.typing() ? "1" : "0"));
        preferences = next;
    }

    public synchronized void setBlocked(String peer, boolean value) throws SQLException {
        if (!valid(peer))
            throw new IllegalArgumentException("Invalid blocked peer");
        var next = new HashSet<>(blocked);
        if (value) {
            if (!next.contains(peer) && next.size() >= 10000)
                throw new IllegalStateException("Blocked peer limit reached");
            next.add(peer);
            settings.saveSetting(PREFIX + peer, "true");
        } else {
            next.remove(peer);
            settings.deleteSetting(PREFIX + peer);
        }
        blocked = Set.copyOf(next);
    }

    private boolean valid(String peer) {
        return peer != null && NodeIdentity.isCanonicalId(peer) && !localId.equals(peer);
    }
}
