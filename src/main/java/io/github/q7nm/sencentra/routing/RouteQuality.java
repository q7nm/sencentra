package io.github.q7nm.sencentra.routing;

import io.github.q7nm.sencentra.network.metrics.NetworkStatistics.RouteMetrics;

public final class RouteQuality {

    public static final long METRICS_LIFETIME_MILLIS = 300_000;
    private static final double UNKNOWN_RTT = 150;
    private static final double HOP_COST = 20;
    private static final double FAILURE_COST = 300;
    private static final double CONSECUTIVE_FAILURE_COST = 100;

    private RouteQuality() {
    }

    public static double score(Route route, RouteMetrics metrics, long now) {
        double base = HOP_COST * route.hopCount();
        if (metrics == null)
            return base + UNKNOWN_RTT;

        long age = Math.max(0, now - metrics.lastMeasuredAt());
        double weight = Math.max(0, 1.0 - (double) age / METRICS_LIFETIME_MILLIS);
        double rtt = Double.isFinite(metrics.smoothedRttMillis())
                ? metrics.smoothedRttMillis()
                : UNKNOWN_RTT;
        double failure = FAILURE_COST * metrics.recentFailureRate()
                + CONSECUTIVE_FAILURE_COST * Math.min(3, metrics.consecutiveFailures());

        return base + UNKNOWN_RTT * (1 - weight) + weight * (rtt + failure);
    }
}
