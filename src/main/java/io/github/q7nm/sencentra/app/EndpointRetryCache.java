package io.github.q7nm.sencentra.app;

import io.github.q7nm.sencentra.peer.PeerAddress;
import io.github.q7nm.sencentra.network.discovery.NetworkAddresses;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Local, temporary evidence about dial attempts, never an identity-to-address
 * binding.
 */
final class EndpointRetryCache {
    static final int CAPACITY = 4096;
    static final long FIRST_DELAY = 15_000;
    static final long MAX_DELAY = 120_000;
    private static final long FORGET_AFTER = 600_000;

    private record Key(String nodeId, String host, int port) {
        static Key of(PeerAddress address) {
            String host = NetworkAddresses.normalizeHost(address.host());
            int zone = host.indexOf('%');
            String normalized = zone < 0 ? host.toLowerCase(Locale.ROOT)
                    : host.substring(0, zone).toLowerCase(Locale.ROOT) + host.substring(zone);
            return new Key(address.nodeId(), normalized, address.port());
        }
    }

    private record Failure(int count, long retryAt) {
    }

    private final LinkedHashMap<Key, Failure> failures = new LinkedHashMap<>(16, 0.75f, true);

    static long now() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    synchronized boolean ready(PeerAddress address, long now) {
        var failure = failures.get(Key.of(address));
        return failure == null || now - failure.retryAt() >= 0;
    }

    synchronized void failed(PeerAddress address, long now) {
        var key = Key.of(address);
        var previous = failures.get(key);
        int count = previous == null || now - previous.retryAt() >= FORGET_AFTER
                ? 1
                : Math.min(4, previous.count() + 1);
        long delay = Math.min(MAX_DELAY, FIRST_DELAY << (count - 1));
        failures.put(key, new Failure(count, now + delay));
        while (failures.size() > CAPACITY) {
            failures.remove(failures.keySet().iterator().next());
        }
    }

    synchronized void succeeded(PeerAddress address) {
        failures.remove(Key.of(address));
    }
}
