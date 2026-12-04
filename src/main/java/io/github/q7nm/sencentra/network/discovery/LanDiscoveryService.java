package io.github.q7nm.sencentra.network.discovery;

import io.github.q7nm.sencentra.network.metrics.TokenBucket;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.identity.NodeIdentity;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

public final class LanDiscoveryService implements AutoCloseable {

    private static final String GROUP_IPV4 = "239.255.77.25";
    private static final String GROUP_IPV6 = "ff12::e17e:77:25";
    private static final int MAX_PEERS = 256;
    private static final int MAX_AUTO_LINKS = 8;
    private static final long RETRY_MILLIS = 30_000;

    private final NodeIdentity identity;
    private final int tcpPort;
    private final InetAddress bindAddress;
    private final Predicate<String> connected;
    private final BiPredicate<LanPeer, BooleanSupplier> connect;
    private final Runnable changed;
    private volatile Run active;
    private final List<Run> retired = new ArrayList<>();
    private boolean closed;

    public LanDiscoveryService(NodeIdentity identity, int tcpPort, InetAddress bindAddress,
            Predicate<String> connected,
            BiPredicate<LanPeer, BooleanSupplier> connect, Runnable changed) {
        this.identity = identity;
        this.tcpPort = tcpPort;
        this.bindAddress = bindAddress;
        this.connected = connected;
        this.connect = connect;
        this.changed = changed;
    }

    public synchronized void start() throws IOException {
        if (closed)
            throw new IllegalStateException("LAN discovery is closed");
        if (active != null)
            return;
        retired.removeIf(run -> Objects.requireNonNull(run).terminated());

        InetAddress ipv4Group = InetAddress.getByName(GROUP_IPV4);
        InetAddress ipv6Group = InetAddress.getByName(GROUP_IPV6);
        var socket = new MulticastSocket(null);
        List<Membership> memberships = new ArrayList<>();
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(NetworkLimits.DEFAULT_PORT));
            socket.setTimeToLive(1);

            for (NetworkInterface iface : NetworkInterface.networkInterfaces().toList()) {
                try {
                    if (!iface.isUp() || iface.isLoopback() || !iface.supportsMulticast())
                        continue;
                    if (bindAddress != null && iface.inetAddresses().noneMatch(bindAddress::equals))
                        continue;
                    for (InetAddress group : List.of(ipv6Group, ipv4Group)) {
                        boolean v6 = group instanceof Inet6Address;
                        if (bindAddress != null && v6 != (bindAddress instanceof Inet6Address))
                            continue;
                        if (iface.inetAddresses().noneMatch(
                                address -> v6 ? address instanceof Inet6Address : address instanceof Inet4Address))
                            continue;
                        try {
                            InetAddress scoped = v6 ? Inet6Address.getByAddress(null,
                                    group.getAddress(), iface.getIndex()) : group;
                            socket.joinGroup(new InetSocketAddress(scoped, NetworkLimits.DEFAULT_PORT), iface);
                            memberships.add(new Membership(scoped, iface));
                        } catch (IOException | RuntimeException ignored) {
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                }
            }

            if (memberships.isEmpty())
                throw new IOException("No multicast interface available");
            Run run = new Run(socket, List.copyOf(memberships));
            run.reader = new Thread(() -> receive(run), "sencentra-lan-reader");
            run.reader.setDaemon(true);
            active = run;
            run.reader.start();
            run.worker.scheduleWithFixedDelay(() -> announce(run), 0, 10, TimeUnit.SECONDS);
            run.worker.scheduleWithFixedDelay(() -> connectNext(run), 1, 2, TimeUnit.SECONDS);
        } catch (IOException | RuntimeException exception) {
            if (active != null && active.socket == socket)
                stop();
            else
                socket.close();
            throw exception;
        }
    }

    public boolean isRunning() {
        return active != null;
    }

    public List<LanPeer> getPeers() {
        Run run = active;
        if (run == null)
            return List.of();
        synchronized (run) {
            long now = System.currentTimeMillis();
            return run.peers.values().stream()
                    .filter(peer -> now - peer.seenAt() <= LanBeacon.MAX_AGE_MILLIS)
                    .sorted(Comparator
                            .comparing((LanPeer nonnullValue) -> Objects.requireNonNull(nonnullValue).nodeId())
                            .thenComparingInt(peer -> NetworkAddresses.familyPriority(peer.host())))
                    .toList();
        }
    }

    public void suppress(String nodeId) {
        Run run = active;
        if (run == null)
            return;
        synchronized (run) {
            if (run.peers.values().stream().anyMatch(peer -> peer.nodeId().equals(nodeId))
                    && run.suppressed.size() < MAX_PEERS) {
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
            retired.add(run);
            retired.removeIf(previous -> Objects.requireNonNull(previous).terminated());
            changed.run();
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        stop();
    }

    public boolean awaitTermination(long millis) throws InterruptedException {
        List<Run> runs;
        synchronized (this) {
            if (!closed)
                return false;
            retired.removeIf(run -> Objects.requireNonNull(run).terminated());
            runs = List.copyOf(retired);
        }
        List<ShutdownWait.Awaiter> workers = new ArrayList<>();
        for (Run run : runs) {
            workers.add(ShutdownWait.executor(run.worker));
            workers.add(run::awaitReader);
        }
        return ShutdownWait.awaitAll(millis, workers.toArray(ShutdownWait.Awaiter[]::new));
    }

    private void announce(Run run) {
        if (active != run)
            return;
        try {
            byte[] bytes = LanBeacon.encode(identity, tcpPort);
            for (Membership membership : run.memberships) {
                try {
                    var packet = new DatagramPacket(bytes, bytes.length,
                            membership.group(), NetworkLimits.DEFAULT_PORT);
                    if (bindAddress == null) {
                        run.socket.setNetworkInterface(membership.iface());
                        run.socket.send(packet);
                    } else {
                        try (var sender = new MulticastSocket(new InetSocketAddress(bindAddress, 0))) {
                            sender.setNetworkInterface(membership.iface());
                            sender.setTimeToLive(1);
                            sender.send(packet);
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                }
            }
        } catch (Exception exception) {
            if (active == run)
                System.err.println("[sencentra] LAN announcement failed");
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
                    System.err.println("[sencentra] LAN discovery receiver stopped");
                    synchronized (this) {
                        if (active == run)
                            stop();
                    }
                }
                return;
            }

            if (!run.incoming.tryConsume(1) || packet.getLength() > LanBeacon.MAX_BYTES)
                continue;
            try {
                InetAddress source = onLinkSource(packet.getAddress(), run.memberships);
                if (source == null || !admitSource(run, source))
                    continue;
                var ad = LanBeacon.decode(packet.getData(), packet.getLength());
                if (identity.nodeId().equals(ad.nodeId()))
                    continue;

                boolean updated;
                synchronized (run) {
                    if (active != run)
                        return;
                    Endpoint endpoint = new Endpoint(ad.nodeId(), source.getHostAddress(), ad.port());
                    LanPeer previous = run.peers.get(endpoint);
                    if (previous != null && previous.announcedAt() >= ad.timestamp())
                        continue;
                    if (previous == null && run.peers.size() >= MAX_PEERS)
                        continue;

                    if (previous == null && run.peers.values().stream()
                            .filter(peer -> peer.nodeId().equals(ad.nodeId())).count() >= 8)
                        continue;
                    var peer = new LanPeer(ad.nodeId(), source.getHostAddress(),
                            ad.port(), ad.timestamp(), System.currentTimeMillis());
                    run.peers.put(endpoint, peer);
                    updated = previous == null || !previous.host().equals(peer.host())
                            || previous.port() != peer.port();
                }
                if (updated)
                    changed.run();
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
                if (run.sources.size() >= MAX_PEERS)
                    return false;
                source = new Source();
                run.sources.put(address, source);
            }
            source.lastSeen = now;
            return source.bucket.tryConsume(1);
        }
    }

    private void connectNext(Run run) {
        if (active != run)
            return;
        try {
            LanPeer candidate;
            boolean expired;
            synchronized (run) {
                expired = prune(run);
                run.autoLinks.removeIf(id -> !connected.test(id));
                if (run.autoLinks.size() >= MAX_AUTO_LINKS)
                    candidate = null;
                else {
                    long now = System.currentTimeMillis();
                    candidate = run.peers.values().stream()
                            .filter(peer -> identity.nodeId().compareTo(peer.nodeId()) < 0)
                            .filter(peer -> !connected.test(peer.nodeId()))
                            .filter(peer -> !run.suppressed.contains(peer.nodeId()))
                            .filter(peer -> now - peer.seenAt() <= LanBeacon.MAX_AGE_MILLIS)
                            .filter(peer -> now >= run.retryAt.getOrDefault(key(peer), 0L))
                            .min(Comparator.<LanPeer>comparingInt(peer -> NetworkAddresses.familyPriority(peer.host()))
                                    .thenComparingLong(peer -> run.retryAt.getOrDefault(key(peer), 0L)))
                            .orElse(null);
                    if (candidate != null)
                        run.retryAt.put(key(candidate), now + RETRY_MILLIS);
                }
            }
            if (expired)
                changed.run();
            if (candidate != null && connect.test(candidate, () -> permitted(run, candidate))) {
                synchronized (run) {
                    if (active == run)
                        run.autoLinks.add(candidate.nodeId());
                }
            }
        } catch (RuntimeException exception) {
            if (active == run)
                System.err.println("[sencentra] LAN connection attempt failed");
        }
    }

    private boolean permitted(Run run, LanPeer peer) {
        synchronized (run) {
            LanPeer current = run.peers.get(key(peer));
            return active == run && !run.suppressed.contains(peer.nodeId())
                    && current != null && current.host().equals(peer.host())
                    && current.port() == peer.port()
                    && System.currentTimeMillis() - current.seenAt() <= LanBeacon.MAX_AGE_MILLIS;
        }
    }

    private boolean prune(Run run) {
        long now = System.currentTimeMillis();
        boolean changed = run.peers.entrySet()
                .removeIf(entry -> now - entry.getValue().seenAt() > LanBeacon.MAX_AGE_MILLIS);
        run.retryAt.keySet().retainAll(run.peers.keySet());
        return changed;
    }

    private static Endpoint key(LanPeer peer) {
        return new Endpoint(peer.nodeId(), peer.host(), peer.port());
    }

    private static InetAddress onLinkSource(InetAddress source, List<Membership> memberships)
            throws UnknownHostException {
        if (source.isAnyLocalAddress() || source.isMulticastAddress() || source.isLoopbackAddress()) {
            return null;
        }
        byte[] remote = source.getAddress();
        Set<Integer> matchingInterfaces = new HashSet<>();
        for (Membership membership : memberships) {
            if ((membership.group() instanceof Inet6Address) != (source instanceof Inet6Address))
                continue;
            NetworkInterface iface = membership.iface();
            if (source instanceof Inet6Address v6 && v6.getScopeId() != 0
                    && v6.getScopeId() != iface.getIndex())
                continue;
            for (InterfaceAddress entry : iface.getInterfaceAddresses()) {
                byte[] local = entry.getAddress().getAddress();
                if (local.length != remote.length)
                    continue;
                int prefix = entry.getNetworkPrefixLength();
                if (prefix < 1 || prefix > local.length * 8)
                    continue;
                if (samePrefix(remote, local, prefix))
                    matchingInterfaces.add(iface.getIndex());
            }
        }
        if (matchingInterfaces.isEmpty())
            return null;
        if (source instanceof Inet6Address v6 && v6.isLinkLocalAddress() && v6.getScopeId() == 0) {
            if (matchingInterfaces.size() != 1)
                return null;
            return Inet6Address.getByAddress(null, remote, matchingInterfaces.iterator().next());
        }
        return source;
    }

    private static boolean samePrefix(byte[] first, byte[] second, int prefix) {
        int whole = prefix / 8;
        for (int i = 0; i < whole; i++) {
            if (first[i] != second[i])
                return false;
        }
        int remaining = prefix % 8;
        if (remaining == 0)
            return true;
        int mask = (0xff << (8 - remaining)) & 0xff;
        return (first[whole] & mask) == (second[whole] & mask);
    }

    private record Membership(InetAddress group, NetworkInterface iface) {
    }

    private record Endpoint(String nodeId, String host, int port) {
    }

    private static final class Run {
        final MulticastSocket socket;
        final List<Membership> memberships;
        Thread reader;
        final ScheduledExecutorService worker = Executors.newScheduledThreadPool(2, task -> {
            Thread thread = new Thread(task, "sencentra-lan-worker");
            thread.setDaemon(true);
            return thread;
        });
        final TokenBucket incoming = new TokenBucket(128, 32);
        final Map<InetAddress, Source> sources = new HashMap<>();
        final Map<Endpoint, LanPeer> peers = new HashMap<>();
        final Map<Endpoint, Long> retryAt = new HashMap<>();
        final Set<String> autoLinks = new HashSet<>();
        final Set<String> suppressed = new HashSet<>();

        Run(MulticastSocket socket, List<Membership> memberships) {
            this.socket = socket;
            this.memberships = memberships;
        }

        boolean terminated() {
            return worker.isTerminated() && !reader.isAlive();
        }

        boolean awaitReader(long millis) throws InterruptedException {
            if (millis > 0)
                reader.join(millis);
            return !reader.isAlive();
        }
    }

    private static final class Source {
        final TokenBucket bucket = new TokenBucket(8, 2);
        long lastSeen;
    }
}
