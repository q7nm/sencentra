package io.github.q7nm.spark.app;

import io.github.q7nm.spark.peer.Contact;
import io.github.q7nm.spark.peer.DirectoryEntry;
import io.github.q7nm.spark.peer.PeerInfo;
import io.github.q7nm.spark.storage.directory.ContactStorage;
import io.github.q7nm.spark.storage.directory.PeerStorage;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

public final class ContactService {
    private final String localNodeId;
    private final ContactStorage contacts;
    private final PeerStorage peers;
    private final Predicate<String> connected;
    private final ChatService chat;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public ContactService(String localNodeId, ContactStorage contacts,
            PeerStorage peers, Predicate<String> connected, ChatService chat) {
        this.localNodeId = localNodeId;
        this.contacts = contacts;
        this.peers = peers;
        this.connected = connected;
        this.chat = chat;
    }

    public void addContact(String nodeId, String nickname) throws SQLException {
        validateId(nodeId);
        contacts.add(nodeId, normalizeName(nickname));
        notifyChanged();
    }

    public CompletableFuture<Void> addAndResolveContact(String nodeId, String nickname)
            throws SQLException {
        addContact(nodeId, nickname);
        return resolveContact(nodeId);
    }

    public void removeContact(String nodeId) throws SQLException {
        validateId(nodeId);
        contacts.remove(nodeId);
        notifyChanged();
    }

    public void renameContact(String nodeId, String nickname) throws SQLException {
        validateId(nodeId);
        contacts.rename(nodeId, normalizeName(nickname));
        notifyChanged();
    }

    public void setManualAddress(String nodeId, String host, Integer port) throws SQLException {
        validateId(nodeId);
        if (host != null) {
            host = host.strip();
            if (host.isEmpty() || host.length() > 255
                    || host.chars().anyMatch(c -> Character.isWhitespace(c)
                            || Character.isISOControl(c))
                    || port == null || port < 1 || port > 65535) {
                throw new IllegalArgumentException("Invalid host or port");
            }
        } else if (port != null) {
            throw new IllegalArgumentException("Host is required");
        }
        contacts.setAddress(nodeId, host, port);
        notifyChanged();
    }

    public CompletableFuture<Void> resolveContact(String nodeId) {
        validateId(nodeId);
        return chat.prepareConversation(nodeId);
    }

    public List<DirectoryEntry> getContacts(String query, int limit, int offset)
            throws SQLException {
        Map<String, PeerInfo> known = new HashMap<>();
        for (PeerInfo peer : peers.findAllPeers()) known.put(peer.nodeId(), peer);
        List<DirectoryEntry> entries = new ArrayList<>();
        for (Contact contact : contacts.findAll()) {
            entries.add(toEntry(contact.nodeId(), known.get(contact.nodeId()), contact));
        }
        return filter(entries, query, limit, offset);
    }

    public List<DirectoryEntry> searchDiscovered(String query, int limit, int offset)
            throws SQLException {
        Map<String, Contact> saved = new HashMap<>();
        for (Contact contact : contacts.findAll()) saved.put(contact.nodeId(), contact);
        List<DirectoryEntry> entries = new ArrayList<>();
        for (PeerInfo peer : peers.findAllPeers()) {
            if (!saved.containsKey(peer.nodeId()) && !localNodeId.equals(peer.nodeId())) {
                entries.add(toEntry(peer.nodeId(), peer, null));
            }
        }
        return filter(entries, query, limit, offset);
    }

    public String getLabel(String nodeId) throws SQLException {
        return toEntry(nodeId, peers.findPeerById(nodeId).orElse(null),
                contacts.find(nodeId).orElse(null)).label();
    }

    public Runnable subscribe(Runnable listener) {
        Objects.requireNonNull(listener);
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    public void notifyChanged() {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException exception) {
                System.err.println("[spark] Contact listener failed: " + exception.getMessage());
            }
        }
    }

    private DirectoryEntry toEntry(String nodeId, PeerInfo peer, Contact contact) {
        return new DirectoryEntry(nodeId, peer == null ? null : peer.displayName(),
                contact == null ? null : contact.nickname(), contact != null,
                peer != null, connected.test(nodeId), contact == null ? null : contact.manualHost(),
                contact == null ? null : contact.manualPort());
    }

    private List<DirectoryEntry> filter(List<DirectoryEntry> entries,
            String query, int limit, int offset) {
        if (limit < 1 || limit > 500 || offset < 0) {
            throw new IllegalArgumentException("Invalid directory page");
        }
        String term = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        return entries.stream()
                .filter(entry -> matches(entry.nodeId(), term)
                        || matches(entry.displayName(), term) || matches(entry.nickname(), term))
                .sorted(Comparator.comparing(DirectoryEntry::label,
                        String.CASE_INSENSITIVE_ORDER).thenComparing(DirectoryEntry::nodeId))
                .skip(offset).limit(limit).toList();
    }

    private boolean matches(String value, String term) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(term);
    }

    private void validateId(String nodeId) {
        if (nodeId == null || !nodeId.matches("[0-9a-f]{64}") || nodeId.equals(localNodeId)) {
            throw new IllegalArgumentException("Invalid contact node ID");
        }
    }

    private String normalizeName(String value) {
        if (value == null || value.isBlank()) return null;
        String name = value.strip();
        if (name.length() > 64 || name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid contact name");
        }
        return name;
    }
}
