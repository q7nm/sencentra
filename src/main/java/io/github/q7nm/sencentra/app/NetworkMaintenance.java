package io.github.q7nm.sencentra.app;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.config.NetworkLimits;

final class NetworkMaintenance {

    private final ScheduledExecutorService timers = lane("timers");
    private final ScheduledExecutorService storage = lane("storage");
    private final ScheduledExecutorService ping = lane("ping");
    private final ScheduledExecutorService gossip = lane("gossip");
    private boolean started;
    private boolean stopped;

    private static ScheduledExecutorService lane(String name) {
        return Executors.newSingleThreadScheduledExecutor(
                task -> ShutdownWait.newWorker(task, "sencentra-maintenance-" + name));
    }

    synchronized void start(Runnable expireNetwork, Runnable expireTyping, Runnable expireProfiles,
            Runnable cleanupRelay, Runnable refreshProfiles, Runnable pingPeers, Runnable refreshGossip,
            Runnable optimizeDatabase) {
        if (stopped)
            throw new IllegalStateException("Network maintenance is stopped");
        if (started)
            return;
        started = true;
        timers.scheduleWithFixedDelay(expireNetwork, 15, 15, TimeUnit.SECONDS);
        timers.scheduleWithFixedDelay(expireTyping, 1, 1, TimeUnit.SECONDS);
        timers.scheduleWithFixedDelay(expireProfiles, 1, 1, TimeUnit.SECONDS);
        storage.scheduleWithFixedDelay(cleanupRelay, 15, 15, TimeUnit.SECONDS);
        storage.scheduleWithFixedDelay(refreshProfiles, 1, 3, TimeUnit.SECONDS);
        storage.scheduleWithFixedDelay(optimizeDatabase, 15, 360, TimeUnit.MINUTES);
        ping.scheduleWithFixedDelay(pingPeers, 15, 15, TimeUnit.SECONDS);
        gossip.scheduleWithFixedDelay(refreshGossip, NetworkLimits.GOSSIP_INTERVAL_MILLIS,
                NetworkLimits.GOSSIP_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
    }

    synchronized void stop() {
        stopped = true;
        ShutdownWait.stopAll(timers::shutdownNow, storage::shutdownNow, ping::shutdownNow, gossip::shutdownNow);
    }

    boolean awaitTermination(long millis) throws InterruptedException {
        return ShutdownWait.awaitAll(millis, ShutdownWait.executor(timers), ShutdownWait.executor(storage),
                ShutdownWait.executor(ping), ShutdownWait.executor(gossip));
    }
}
