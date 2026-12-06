package io.github.q7nm.sencentra.network.metrics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

public final class NetworkStatistics {

    private static final int MAX_MEASURED_PATHS = 2048;

    private final long startedAt = System.nanoTime();
    private final LongAdder sentFrames = new LongAdder();
    private final LongAdder receivedFrames = new LongAdder();
    private final LongAdder sentBytes = new LongAdder();
    private final LongAdder receivedBytes = new LongAdder();
    private final LongAdder rejectedFrames = new LongAdder();
    private final LongAdder rejectedControlPackets = new LongAdder();
    private final LongAdder invalidPackets = new LongAdder();
    private final LongAdder relayedPackets = new LongAdder();
    private final LongAdder relayedBytes = new LongAdder();
    private final LongAdder originatedBytes = new LongAdder();
    private final LongAdder originatedPackets = new LongAdder();
    private final LongAdder deliveredPackets = new LongAdder();
    private final LongAdder failedForwardings = new LongAdder();
    private final LongAdder successfulProbes = new LongAdder();
    private final LongAdder failedProbes = new LongAdder();

    private final Map<List<String>, RouteMetrics> metrics = new LinkedHashMap<>(16, 0.75f, true);

    public void frameSent(int bytes) {
        sentFrames.increment();
        sentBytes.add(bytes);
    }

    public void frameReceived(int bytes) {
        receivedFrames.increment();
        receivedBytes.add(bytes);
    }

    public void rejectFrame() {
        rejectedFrames.increment();
    }

    public void rejectControlPacket() {
        rejectedControlPackets.increment();
    }

    public void invalidPacket() {
        invalidPackets.increment();
    }

    public void relayPacket(int bytes) {
        relayedPackets.increment();
        relayedBytes.add(bytes);
    }

    public void originatePacket(int bytes) {
        originatedPackets.increment();
        originatedBytes.add(bytes);
    }

    public void deliverPacket() {
        deliveredPackets.increment();
    }

    public void forwardingFailed() {
        failedForwardings.increment();
    }

    public synchronized void recordProbe(List<String> path, boolean success, long elapsedNanos) {
        if (success)
            successfulProbes.increment();
        else
            failedProbes.increment();

        List<String> key = List.copyOf(path);
        RouteMetrics previous = metrics.get(key);
        if (previous == null && metrics.size() >= MAX_MEASURED_PATHS) {
            metrics.remove(metrics.keySet().iterator().next());
        }

        long successes = previous == null ? 0 : previous.successes();
        long failures = previous == null ? 0 : previous.failures();
        double last = previous == null ? Double.NaN : previous.lastRttMillis();
        double average = previous == null ? Double.NaN : previous.smoothedRttMillis();
        long now = System.currentTimeMillis();
        boolean stale = previous == null || now - previous.lastMeasuredAt() >= 300_000;
        double recentFailureRate = previous == null || stale ? (success ? 0 : 1)
                : 0.8 * previous.recentFailureRate() + 0.2 * (success ? 0 : 1);
        int consecutiveFailures = success ? 0
                : previous == null || stale ? 1 : Math.min(3, previous.consecutiveFailures() + 1);
        if (stale)
            average = Double.NaN;

        if (success) {
            successes++;
            last = Math.max(0, elapsedNanos) / 1_000_000.0;
            average = Double.isNaN(average) ? last : 0.8 * average + 0.2 * last;
        } else {
            failures++;
        }
        metrics.put(key,
                new RouteMetrics(key, successes, failures, last, average, now, recentFailureRate, consecutiveFailures));
    }

    public synchronized List<RouteMetrics> getRouteMetrics() {
        return List.copyOf(new ArrayList<>(metrics.values()));
    }

    public synchronized Optional<RouteMetrics> findRouteMetrics(List<String> path) {
        return Optional.ofNullable(metrics.get(path));
    }

    public Snapshot snapshot() {
        return new Snapshot(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedAt), sentFrames.sum(),
                receivedFrames.sum(), sentBytes.sum(), receivedBytes.sum(), rejectedFrames.sum(),
                rejectedControlPackets.sum(), invalidPackets.sum(), originatedPackets.sum(), relayedPackets.sum(),
                deliveredPackets.sum(), failedForwardings.sum(), successfulProbes.sum(), failedProbes.sum(),
                originatedBytes.sum(), relayedBytes.sum());
    }

    public record Snapshot(long uptimeSeconds, long sentFrames, long receivedFrames, long sentBytes, long receivedBytes,
            long rejectedFrames, long rejectedControlPackets, long invalidPackets, long originatedPackets,
            long relayedPackets, long deliveredPackets, long failedForwardings, long successfulProbes,
            long failedProbes, long originatedBytes, long relayedBytes) {
    }

    public record RouteMetrics(List<String> path, long successes, long failures, double lastRttMillis,
            double smoothedRttMillis, long lastMeasuredAt, double recentFailureRate, int consecutiveFailures) {

        public RouteMetrics {
            path = List.copyOf(path);
        }

        public double successRate() {
            return (double) successes / (successes + failures);
        }
    }
}
