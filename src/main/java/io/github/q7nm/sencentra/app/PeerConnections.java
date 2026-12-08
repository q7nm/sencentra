package io.github.q7nm.sencentra.app;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.github.q7nm.sencentra.network.discovery.LanDiscoveryService;
import io.github.q7nm.sencentra.network.discovery.LanPeer;
import io.github.q7nm.sencentra.network.discovery.NetworkAddresses;
import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.peer.Neighbor;
import io.github.q7nm.sencentra.peer.PeerAddress;
import io.github.q7nm.sencentra.peer.PeerManager;
import io.github.q7nm.sencentra.peer.reconnect.ReconnectService;
import io.github.q7nm.sencentra.storage.directory.ContactStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

final class PeerConnections {

    @FunctionalInterface
    interface Dialer {

        PeerConnection connect(PeerAddress address, BooleanSupplier allowed, Consumer<String> authenticated,
                int timeout) throws IOException;
    }

    private final ContactStorage contactStorage;
    private final PeerStorage peerStorage;
    private final PeerManager peerManager;
    private final LanDiscoveryService lanDiscovery;
    private final ReconnectService reconnectService;
    private final BooleanSupplier open;
    private final Dialer dialer;
    private final Runnable changed;
    private final Set<String> connecting = ConcurrentHashMap.newKeySet();
    private final EndpointRetryCache addressRetries = new EndpointRetryCache();

    PeerConnections(ContactStorage contactStorage, PeerStorage peerStorage, PeerManager peerManager,
            LanDiscoveryService lanDiscovery, ReconnectService reconnectService, BooleanSupplier open, Dialer dialer,
            Runnable changed) {
        this.contactStorage = contactStorage;
        this.peerStorage = peerStorage;
        this.peerManager = peerManager;
        this.lanDiscovery = lanDiscovery;
        this.reconnectService = reconnectService;
        this.open = open;
        this.dialer = dialer;
        this.changed = changed;
    }

    boolean connectLanPeer(LanPeer peer, BooleanSupplier permitted) {
        String nodeId = peer.nodeId();
        BooleanSupplier allowed = () -> open.getAsBoolean() && permitted.getAsBoolean();
        if (!allowed.getAsBoolean())
            return false;
        if (peerManager.isConnected(nodeId))
            return true;
        if (!connecting.add(nodeId))
            return false;

        try {
            if (!allowed.getAsBoolean())
                return false;
            PeerAddress address = new PeerAddress(nodeId, peer.host(), peer.port(), null);
            return tryConnectAddress(nodeId, address, System.nanoTime() + TimeUnit.SECONDS.toNanos(6), 3000, allowed,
                    authenticatedId -> {
                    });
        } finally {
            connecting.remove(nodeId);
        }
    }

    boolean restoreNeighbor(Neighbor neighbor) {
        return connectPeer(neighbor.nodeId(), neighbor);
    }

    boolean connectPeer(String destinationId, Neighbor restoring) {
        BooleanSupplier allowed = () -> open.getAsBoolean()
                && (restoring == null || reconnectService.isEnabled(restoring));

        if (!allowed.getAsBoolean()) {
            return false;
        }
        if (peerManager.isConnected(destinationId)) {
            return true;
        }
        if (!connecting.add(destinationId)) {
            return peerManager.isConnected(destinationId);
        }

        try {
            List<PeerAddress> addresses = new ArrayList<>();
            var manual = contactStorage.find(destinationId).orElse(null);
            if (manual != null && manual.manualHost() != null) {
                addCandidate(addresses, new PeerAddress(destinationId, manual.manualHost(), manual.manualPort(), null));
            }

            List<PeerAddress> local = new ArrayList<>();
            for (LanPeer peer : lanDiscovery
                    .getPeers().stream().sorted(Comparator
                            .comparingLong((LanPeer peer) -> Objects.requireNonNull(peer).seenAt()).reversed())
                    .toList()) {
                if (peer.nodeId().equals(destinationId)) {
                    local.add(new PeerAddress(destinationId, peer.host(), peer.port(), null));
                }
            }
            appendPreferred(addresses, local);

            List<PeerAddress> learned = peerStorage.findAddresses(destinationId);
            if (!learned.isEmpty()) {
                long newest = learned.getFirst().announcedAt();
                appendPreferred(addresses,
                        learned.stream().filter(address -> address.announcedAt() == newest).toList());
            }

            reconnectService.find(destinationId).ifPresent(neighbor -> addCandidate(addresses,
                    new PeerAddress(destinationId, neighbor.host(), neighbor.port(), null)));

            appendPreferred(addresses, learned);
            List<PeerAddress> preferred = addresses;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            for (PeerAddress address : preferred) {
                if (!allowed.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    return false;
                }
                if (peerManager.isConnected(destinationId)) {
                    return true;
                }
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) {
                    break;
                }

                Consumer<String> authenticated = peerId -> {
                    if (restoring != null) {
                        try {
                            reconnectService.refresh(restoring, address.host(), address.port());
                            changed.run();
                        } catch (SQLException exception) {
                            System.err.println("[sencentra] Cannot update neighbor: " + exception.getMessage());
                        }
                    }
                };

                if (tryConnectAddress(destinationId, address, deadline, (int) Math.min(1500, remaining), allowed,
                        authenticated)) {
                    return true;
                }
            }
            return peerManager.isConnected(destinationId);
        } catch (SQLException exception) {
            throw new CompletionException(exception);
        } finally {
            connecting.remove(destinationId);
        }
    }

    private void appendPreferred(List<PeerAddress> addresses, List<PeerAddress> candidates) {
        var ipv6 = candidates.stream().filter(a -> NetworkAddresses.familyPriority(a.host()) == 0).toList();
        var other = candidates.stream().filter(a -> NetworkAddresses.familyPriority(a.host()) != 0).toList();
        for (int i = 0; i < Math.max(ipv6.size(), other.size()); i++) {
            if (i < ipv6.size())
                addCandidate(addresses, ipv6.get(i));
            if (i < other.size())
                addCandidate(addresses, other.get(i));
        }
    }

    private void addCandidate(List<PeerAddress> addresses, PeerAddress address) {
        if (addresses.stream().noneMatch(
                candidate -> candidate.host().equals(address.host()) && candidate.port() == address.port())) {
            addresses.add(address);
        }
    }

    private boolean tryConnectAddress(String nodeId, PeerAddress address, long overallDeadline, int timeout,
            BooleanSupplier allowed, Consumer<String> authenticated) {
        if (peerManager.isConnected(nodeId))
            return true;
        if (!allowed.getAsBoolean() || Thread.currentThread().isInterrupted()
                || !addressRetries.ready(address, EndpointRetryCache.now()))
            return false;
        boolean connected = dialAddress(nodeId, address, overallDeadline, timeout, allowed, authenticated);
        if (!connected && open.getAsBoolean() && allowed.getAsBoolean() && !Thread.currentThread().isInterrupted()
                && !peerManager.isConnected(nodeId)) {
            addressRetries.failed(address, EndpointRetryCache.now());
        }
        return connected || peerManager.isConnected(nodeId);
    }

    private boolean dialAddress(String nodeId, PeerAddress address, long overallDeadline, int timeout,
            BooleanSupplier allowed, Consumer<String> authenticated) {
        PeerConnection connection;
        try {
            connection = dialer.connect(address, allowed, authenticated, timeout);
        } catch (IOException | RuntimeException exception) {
            return false;
        }

        long deadline = Math.min(overallDeadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(3));
        boolean accepted = false;
        try {
            while (open.getAsBoolean() && !connection.isClosed() && System.nanoTime() < deadline) {
                if (peerManager.getConnection(nodeId).orElse(null) == connection) {
                    accepted = true;
                    markAddressSuccessful(nodeId, address);
                    return true;
                }
                if (peerManager.isConnected(nodeId)) {
                    return true;
                }
                if (!allowed.getAsBoolean()) {
                    return false;
                }
                Thread.sleep(25);
            }
            return peerManager.isConnected(nodeId);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (!accepted && peerManager.getConnection(nodeId).orElse(null) != connection) {
                connection.close();
            }
        }
    }

    private void markAddressSuccessful(String nodeId, PeerAddress address) {
        addressRetries.succeeded(address);
        try {
            peerStorage.updateAddressLastSuccessful(nodeId, address.host(), address.port(), System.currentTimeMillis());
        } catch (SQLException exception) {
            System.err.println("[sencentra] Cannot update peer address: " + exception.getMessage());
        }
    }
}
