package io.github.q7nm.spark.app;

import io.github.q7nm.spark.peer.Contact;
import io.github.q7nm.spark.peer.DirectoryEntry;
import io.github.q7nm.spark.peer.PeerInfo;
import io.github.q7nm.spark.storage.directory.ContactStorage;
import io.github.q7nm.spark.storage.directory.PeerStorage;

import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

public final class ContactService implements ContactApi {
    private static final System.Logger LOG = System.getLogger(ContactService.class.getName());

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

    @Override
    public void addContact(String nodeId, String nickname) throws SQLException {
        addContact(nodeId,nickname,null,null);
    }

    @Override
    public void addContact(String nodeId,String nickname,String host,Integer port) throws SQLException {
        validateId(nodeId);
        String address=validatedHost(host,port);
        contacts.add(nodeId,normalizeName(nickname),address,port);
        notifyChanged();
    }

    @Override
    public CompletableFuture<Void> addAndResolveContact(String nodeId, String nickname)
            throws SQLException {
        addContact(nodeId, nickname);
        return resolveContact(nodeId);
    }

    @Override
    public void removeContact(String nodeId) throws SQLException {
        validateId(nodeId);
        contacts.remove(nodeId);
        notifyChanged();
    }

    @Override
    public void renameContact(String nodeId, String nickname) throws SQLException {
        validateId(nodeId);
        contacts.rename(nodeId, normalizeName(nickname));
        notifyChanged();
    }

    @Override
    public void setManualAddress(String nodeId, String host, Integer port) throws SQLException {
        validateId(nodeId);
        contacts.setAddress(nodeId,validatedHost(host,port),port);
        notifyChanged();
    }

    private static String validatedHost(String host,Integer port) {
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
        return host;
    }

    @Override
    public CompletableFuture<Void> resolveContact(String nodeId) {
        validateId(nodeId);
        return chat.prepareConversation(nodeId);
    }

    @Override
    public List<DirectoryEntry> getContacts(String query, int limit, int offset) throws SQLException {
        return directoryPage(true,query,limit,offset);
    }

    @Override
    public List<DirectoryEntry> searchDiscovered(String query, int limit, int offset) throws SQLException {
        return directoryPage(false,query,limit,offset);
    }

    @Override
    public List<DirectoryEntry> discoveredPrefix(String query,int limit) throws SQLException {
        return withConnectionState(peers.discoveredPrefix(localNodeId,query,limit));
    }

    private List<DirectoryEntry> directoryPage(boolean saved,String query,int limit,int offset) throws SQLException {
        return withConnectionState(peers.directoryPage(localNodeId,saved,query,limit,offset));
    }

    private List<DirectoryEntry> withConnectionState(List<DirectoryEntry> entries) {
        return entries.stream()
                .<DirectoryEntry>map(e->new DirectoryEntry(e.nodeId(),e.displayName(),e.nickname(),e.contact(),e.discovered(),
                        connected.test(e.nodeId()),e.manualHost(),e.manualPort())).toList();
    }

    @Override
    public DirectoryEntry getEntry(String nodeId) throws SQLException {
        validateId(nodeId);
        return toEntry(nodeId, peers.findPeerById(nodeId).orElse(null), contacts.find(nodeId).orElse(null));
    }

    @Override
    public String getLabel(String nodeId) throws SQLException {
        return toEntry(nodeId, peers.findPeerById(nodeId).orElse(null),
                contacts.find(nodeId).orElse(null)).label();
    }

    @Override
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
                LOG.log(System.Logger.Level.WARNING, "[spark] Contact listener failed: " + exception.getMessage());
            }
        }
    }

    private DirectoryEntry toEntry(String nodeId, PeerInfo peer, Contact contact) {
        return new DirectoryEntry(nodeId, peer == null ? null : peer.displayName(),
                contact == null ? null : contact.nickname(), contact != null,
                peer != null, connected.test(nodeId), contact == null ? null : contact.manualHost(),
                contact == null ? null : contact.manualPort());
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
