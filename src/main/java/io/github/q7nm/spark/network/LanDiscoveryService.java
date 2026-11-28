package io.github.q7nm.spark.network;

import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.identity.NodeIdentity;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

public final class LanDiscoveryService implements AutoCloseable {

    private static final String GROUP = "239.255.77.25";
    private static final int MAX_PEERS = 256;
    private static final int MAX_AUTO_LINKS = 8;
    private static final long RETRY_MILLIS = 30_000;

    private final NodeIdentity identity;
    private final int tcpPort;
    private final Predicate<String> connected;
    private final BiPredicate<LanPeer, BooleanSupplier> connect;
    private final Runnable changed;
    private volatile Run active;
    private boolean closed;

    public LanDiscoveryService(NodeIdentity identity, int tcpPort, Predicate<String> connected,
            BiPredicate<LanPeer, BooleanSupplier> connect, Runnable changed) {
        this.identity = identity;
        this.tcpPort = tcpPort;
        this.connected = connected;
        this.connect = connect;
        this.changed = changed;
    }

    public synchronized void start() throws IOException {
        if (closed) throw new IllegalStateException("LAN discovery is closed");
        if (active != null) return;

        InetAddress group = InetAddress.getByName(GROUP);
        var socket = new MulticastSocket(null);
        List<NetworkInterface> interfaces = new ArrayList<>();
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(NetworkLimits.DEFAULT_PORT));
            socket.setTimeToLive(1);

            for (NetworkInterface iface : NetworkInterface.networkInterfaces().toList()) {
                try {
                    if (!iface.isUp() || iface.isLoopback() || !iface.supportsMulticast()
                            || iface.inetAddresses().noneMatch(Inet4Address.class::isInstance)) continue;
                    socket.joinGroup(new InetSocketAddress(group, NetworkLimits.DEFAULT_PORT), iface);
                    interfaces.add(iface);
                } catch (IOException ignored) {
                }
            }

            if (interfaces.isEmpty()) throw new IOException("No IPv4 multicast interface available");
            Run run = new Run(socket, group, List.copyOf(interfaces));
            active = run;
            Thread reader = new Thread(() -> receive(run), "spark-lan-reader");
            reader.setDaemon(true);
            reader.start();
            run.worker.scheduleWithFixedDelay(() -> announce(run), 0, 10, TimeUnit.SECONDS);
            run.worker.scheduleWithFixedDelay(() -> connectNext(run), 1, 2, TimeUnit.SECONDS);
        } catch (IOException | RuntimeException exception) {
            if (active != null && active.socket == socket) stop();
            else socket.close();
            throw exception;
        }
    }

    public boolean isRunning() {
        return active != null;
    }

    public List<LanPeer> getPeers() {
        Run run = active;
        if (run == null) return List.of();
        synchronized (run) {
            long now = System.currentTimeMillis();
            return run.peers.values().stream()
                    .filter(peer -> now - peer.seenAt() <= LanBeacon.MAX_AGE_MILLIS)
                    .sorted(Comparator.comparing(LanPeer::nodeId)).toList();
        }
    }

    public void suppress(String nodeId) {
        Run run = active;
        if (run == null) return;
        synchronized (run) {
            if (run.peers.containsKey(nodeId) && run.suppressed.size() < MAX_PEERS) {
                run.suppressed.add(nodeId);
            }
        }
    }

    public synchronized void stop() {
        Run run = active;
        active = null;
        if (run != null) {
            run.socket.close();
            run.worker.shutdownNow();
            changed.run();
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        stop();
    }

    private void announce(Run run) {
        if (active != run) return;
        try {
            byte[] bytes = LanBeacon.encode(identity, tcpPort);
            for (NetworkInterface iface : run.interfaces) {
                try {
                    run.socket.setNetworkInterface(iface);
                    run.socket.send(new DatagramPacket(bytes, bytes.length,
                            run.group, NetworkLimits.DEFAULT_PORT));
                } catch (IOException ignored) {
                }
            }
        } catch (Exception exception) {
            if (active == run) System.err.println("[spark] LAN announcement failed");
        }
    }

    private void receive(Run run) {
        byte[] buffer = new byte[LanBeacon.MAX_BYTES + 1];
        while (active == run) {
            var packet = new DatagramPacket(buffer, buffer.length);
            try {
                run.socket.receive(packet);
            } catch (IOException exception) {
                if (active == run) {
                    System.err.println("[spark] LAN discovery receiver stopped");
                    synchronized (this) {
                        if (active == run) stop();
                    }
                }
                return;
            }

            if (!run.incoming.tryConsume(1) || packet.getLength() > LanBeacon.MAX_BYTES
                    || !isOnLink(packet.getAddress(), run.interfaces)) continue;
            try {
                if (!admitSource(run, packet.getAddress())) continue;
                var ad = LanBeacon.decode(packet.getData(), packet.getLength());
                if (identity.nodeId().equals(ad.nodeId())) continue;

                boolean updated;
                synchronized (run) {
                    if (active != run) return;
                    LanPeer previous = run.peers.get(ad.nodeId());
                    if (previous != null && previous.announcedAt() >= ad.timestamp()) continue;
                    if (previous == null && run.peers.size() >= MAX_PEERS) continue;

                    var peer = new LanPeer(ad.nodeId(), packet.getAddress().getHostAddress(),
                            ad.port(), ad.timestamp(), System.currentTimeMillis());
                    run.peers.put(ad.nodeId(), peer);
                    updated = previous == null || !previous.host().equals(peer.host())
                            || previous.port() != peer.port();
                }
                if (updated) changed.run();
            } catch (Exception ignored) {
            }
        }
    }

    private boolean admitSource(Run run, InetAddress address) {
        synchronized (run) {
            long now = System.currentTimeMillis();
            run.sources.entrySet().removeIf(entry -> now - entry.getValue().lastSeen > 120_000);
            Source source = run.sources.get(address);
            if (source == null) {
                if (run.sources.size() >= MAX_PEERS) return false;
                source = new Source();
                run.sources.put(address, source);
            }
            source.lastSeen = now;
            return source.bucket.tryConsume(1);
        }
    }

    private void connectNext(Run run) {
        if (active != run) return;
        try {
            LanPeer candidate;
            boolean expired;
            synchronized (run) {
                expired = prune(run);
                run.autoLinks.removeIf(id -> !connected.test(id));
                if (run.autoLinks.size() >= MAX_AUTO_LINKS) candidate = null;
                else {
                    long now = System.currentTimeMillis();
                    candidate = run.peers.values().stream()
                            .filter(peer -> identity.nodeId().compareTo(peer.nodeId()) < 0)
                            .filter(peer -> !connected.test(peer.nodeId()))
                            .filter(peer -> !run.suppressed.contains(peer.nodeId()))
                            .filter(peer -> now - peer.seenAt() <= LanBeacon.MAX_AGE_MILLIS)
                            .filter(peer -> now >= run.retryAt.getOrDefault(peer.nodeId(), 0L))
                            .min(Comparator.comparingLong(peer ->
                                    run.retryAt.getOrDefault(peer.nodeId(), 0L)))
                            .orElse(null);
                    if (candidate != null) run.retryAt.put(candidate.nodeId(), now + RETRY_MILLIS);
                }
            }
            if (expired) changed.run();
            if (candidate != null && connect.test(candidate, () -> permitted(run, candidate))) {
                synchronized (run) {
                    if (active == run) run.autoLinks.add(candidate.nodeId());
                }
            }
        } catch (RuntimeException exception) {
            if (active == run) System.err.println("[spark] LAN connection attempt failed");
        }
    }

    private boolean permitted(Run run, LanPeer peer) {
        synchronized (run) {
            LanPeer current = run.peers.get(peer.nodeId());
            return active == run && !run.suppressed.contains(peer.nodeId())
                    && current != null && current.host().equals(peer.host())
                    && current.port() == peer.port()
                    && System.currentTimeMillis() - current.seenAt() <= LanBeacon.MAX_AGE_MILLIS;
        }
    }

    private boolean prune(Run run) {
        long now = System.currentTimeMillis();
        boolean changed = run.peers.entrySet().removeIf(entry ->
                now - entry.getValue().seenAt() > LanBeacon.MAX_AGE_MILLIS);
        run.retryAt.keySet().retainAll(run.peers.keySet());
        return changed;
    }

    private static boolean isOnLink(InetAddress source, List<NetworkInterface> interfaces) {
        if (!(source instanceof Inet4Address) || source.isAnyLocalAddress()
                || source.isMulticastAddress() || source.isLoopbackAddress()) return false;
        int ip = ipv4(source);
        for (NetworkInterface iface : interfaces) {
            for (InterfaceAddress entry : iface.getInterfaceAddresses()) {
                if (!(entry.getAddress() instanceof Inet4Address)) continue;
                int prefix = entry.getNetworkPrefixLength();
                if (prefix < 1 || prefix > 32) continue;
                int mask = -1 << (32 - prefix);
                if ((ip & mask) == (ipv4(entry.getAddress()) & mask)) return true;
            }
        }
        return false;
    }

    private static int ipv4(InetAddress address) {
        byte[] bytes = address.getAddress();
        return java.nio.ByteBuffer.wrap(bytes).getInt();
    }

    private static final class Run {
        final MulticastSocket socket;
        final InetAddress group;
        final List<NetworkInterface> interfaces;
        final ScheduledExecutorService worker = Executors.newScheduledThreadPool(2, task -> {
            Thread thread = new Thread(task, "spark-lan-worker");
            thread.setDaemon(true);
            return thread;
        });
        final TokenBucket incoming = new TokenBucket(128, 32);
        final Map<InetAddress, Source> sources = new HashMap<>();
        final Map<String, LanPeer> peers = new HashMap<>();
        final Map<String, Long> retryAt = new HashMap<>();
        final Set<String> autoLinks = new HashSet<>();
        final Set<String> suppressed = new HashSet<>();

        Run(MulticastSocket socket, InetAddress group, List<NetworkInterface> interfaces) {
            this.socket = socket;
            this.group = group;
            this.interfaces = interfaces;
        }
    }

    private static final class Source {
        final TokenBucket bucket = new TokenBucket(8, 2);
        long lastSeen;
    }
}
