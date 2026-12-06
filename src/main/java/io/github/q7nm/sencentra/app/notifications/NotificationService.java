package io.github.q7nm.sencentra.app.notifications;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.ReceivedFileOffer;
import io.github.q7nm.sencentra.messaging.model.ReceivedMessage;
import io.github.q7nm.sencentra.storage.SettingsStorage;

public final class NotificationService {

    private static final String PREFERENCES = "notification_preferences";
    private static final String MUTE_PREFIX = "notification_muted_";
    private static final int MAX_MUTED = 10000;
    private static final int MAX_BURST = 10;
    private static final long WINDOW = TimeUnit.SECONDS.toNanos(10);

    private final SettingsStorage settings;
    private final LongSupplier clock;
    private volatile NotificationPreferences preferences;
    private volatile Set<String> muted;
    private volatile String focusedPeer;
    private final ArrayDeque<Long> recent = new ArrayDeque<>();

    public NotificationService(SettingsStorage settings) throws SQLException {
        this(settings, System::nanoTime);
    }

    NotificationService(SettingsStorage settings, LongSupplier clock) throws SQLException {
        this.settings = Objects.requireNonNull(settings);
        this.clock = Objects.requireNonNull(clock);
        Map<String, String> values = settings.findAllSettings();
        preferences = decode(values.get(PREFERENCES));
        var peers = new HashSet<String>();
        for (var entry : values.entrySet()) {
            if (entry.getKey().startsWith(MUTE_PREFIX) && "true".equals(entry.getValue())) {
                String peer = entry.getKey().substring(MUTE_PREFIX.length());
                if (validPeer(peer))
                    peers.add(peer);
            }
        }
        muted = Set.copyOf(peers);
    }

    public NotificationPreferences preferences() {
        return preferences;
    }

    public Set<String> mutedPeers() {
        return muted;
    }

    public synchronized void configure(NotificationPreferences next) throws SQLException {
        Objects.requireNonNull(next);
        settings.saveSetting(PREFERENCES, encode(next));
        preferences = next;
    }

    public synchronized void setMuted(String peerId, boolean value) throws SQLException {
        if (!validPeer(peerId))
            throw new IllegalArgumentException("Invalid notification peer");
        var next = new HashSet<>(muted);
        if (value) {
            if (!next.contains(peerId) && next.size() >= MAX_MUTED)
                throw new IllegalStateException("Muted conversation limit reached");
            next.add(peerId);
            settings.saveSetting(MUTE_PREFIX + peerId, "true");
        } else {
            next.remove(peerId);
            settings.deleteSetting(MUTE_PREFIX + peerId);
        }
        muted = Set.copyOf(next);
    }

    public void setFocusedPeer(String peerId) {
        if (peerId != null && !validPeer(peerId))
            throw new IllegalArgumentException("Invalid focused conversation");
        focusedPeer = peerId;
    }

    public Optional<NotificationNotice> incomingMessage(ReceivedMessage message) {
        Objects.requireNonNull(message);
        return decide(message.sourceId(), message.messageId(), NotificationNotice.Kind.MESSAGE, message.text());
    }

    public Optional<NotificationNotice> incomingFile(ReceivedFileOffer file) {
        Objects.requireNonNull(file);
        String caption = file.caption() == null ? "" : file.caption().strip();
        String text = file.photo() ? "Photo" : "File · " + file.fileName();
        if (!caption.isEmpty())
            text += " · " + caption;
        return decide(file.sourceId(), file.transferId(), NotificationNotice.Kind.FILE_OFFER, text);
    }

    private Optional<NotificationNotice> decide(String peer, String id, NotificationNotice.Kind kind, String text) {
        var policy = preferences;
        if (!validPeer(peer) || id == null || id.isBlank() || !policy.enabled() || muted.contains(peer)
                || peer.equals(focusedPeer) || (kind == NotificationNotice.Kind.MESSAGE && !policy.messageAlerts())
                || (kind == NotificationNotice.Kind.FILE_OFFER && !policy.fileAlerts()))
            return Optional.empty();
        if (!allowBurst())
            return Optional.empty();
        return Optional.<NotificationNotice>of(
                new NotificationNotice(peer, id, kind, policy.previews() ? preview(text) : null, policy.sound()));
    }

    private boolean allowBurst() {
        synchronized (recent) {
            long now = clock.getAsLong();
            while (!recent.isEmpty() && now - recent.getFirst() >= WINDOW)
                recent.removeFirst();
            if (recent.size() >= MAX_BURST)
                return false;
            recent.addLast(now);
            return true;
        }
    }

    private static String preview(String text) {
        if (text == null)
            return "";
        String safe = text.replaceAll("[\\p{Cc}\\p{Cf}]", " ").strip();
        int points = safe.codePointCount(0, safe.length());
        return points <= 120 ? safe : safe.substring(0, safe.offsetByCodePoints(0, 120)) + "…";
    }

    private static boolean validPeer(String peer) {
        return peer != null && NodeIdentity.isCanonicalId(peer);
    }

    private static String encode(NotificationPreferences p) {
        return "1:" + (p.enabled() ? "1" : "0") + (p.messageAlerts() ? "1" : "0") + (p.fileAlerts() ? "1" : "0")
                + (p.previews() ? "1" : "0") + (p.sound() ? "1" : "0") + (p.sender() ? "1" : "0");
    }

    private static NotificationPreferences decode(String value) {
        if (value == null)
            return NotificationPreferences.defaults();
        if (!value.matches("1:[01]{6}"))
            return new NotificationPreferences(false, false, false, false, false, false);
        return new NotificationPreferences(value.charAt(2) == '1', value.charAt(3) == '1', value.charAt(4) == '1',
                value.charAt(5) == '1', value.charAt(6) == '1', value.charAt(7) == '1');
    }
}
