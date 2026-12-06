package io.github.q7nm.sencentra.files.transfer;

import io.github.q7nm.sencentra.files.transit.FileRouteRefusal;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.routing.Route;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class FileFailoverCheck {

    private static final String A = "a".repeat(64), B = "b".repeat(64),
            R = "c".repeat(64), S = "d".repeat(64), T = "e".repeat(64);

    public static void main(String[] args) {
        AtomicLong clock = new AtomicLong();
        var planner = new FileRoutePlanner(clock::get);
        String id = UUID.randomUUID().toString(), other = UUID.randomUUID().toString();
        Route first = route(A, R, B), shared = route(A, T, R, B), alternate = route(A, S, B);
        planner.update(id, List.of(first, shared, alternate));
        planner.update(other, List.of(first));
        require(planner.select(id).equals(first), "first ranked route");
        planner.failed(id, first.path());
        require(planner.select(id).equals(shared), "timeout cools only exact path");
        require(planner.exclusions(id).nodes().isEmpty(), "timeout does not accuse relay");
        require(planner.exclusions(id).paths().equals(List.of(first.path())), "cooled path exported");

        planner.refused(id, R, FileRouteRefusal.Reason.POLICY, shared.path());
        require(planner.select(id).equals(alternate), "signed refusal excludes relay across paths");
        require(planner.exclusions(id).nodes().equals(List.of(R)), "relay exclusion");
        require(planner.select(other).equals(first), "unrelated transfer unaffected");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(11));
        require(planner.select(id) == null, "cached route must be reverified");
        planner.update(id, List.of(first, shared, alternate));
        require(planner.select(id).equals(alternate), "refusal survives cache refresh");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(20));
        planner.update(id, List.of(first, alternate));
        require(planner.select(id).equals(first), "recovered relay eligible after cooldown");
        planner.refused(id, R, FileRouteRefusal.Reason.RATE, first.path());
        require(planner.select(id).equals(alternate), "rate refusal switches path");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(6));
        require(planner.select(id).equals(first), "short rate cooldown expires");
        planner.update(other, List.of(first, shared));
        planner.refused(other, R, FileRouteRefusal.Reason.RATE, first.path());
        require(planner.select(other).equals(first), "rate without independent alternative retains route");
        require(planner.exclusions(other).nodes().isEmpty() && planner.exclusions(other).paths().isEmpty(),
                "rate without alternative does not exclude route");
        planner.refused(other, R, FileRouteRefusal.Reason.POLICY, first.path());
        require(planner.select(other) == null, "policy refusal still excludes sole relay");
        planner.complete(id);
        require(planner.select(id) == null && planner.exclusions(id).nodes().isEmpty(), "terminal state released");

        var tracker = new FileAttemptTracker(clock::get);
        var attempt = new FileRouteRefusal.Attempt(UUID.randomUUID().toString(),
                PacketType.FILE_CHUNK, id, 1, 0, first.path());
        var pending = tracker.register(attempt, 0, 1000);
        require(tracker.takeDue(id, 0, 999) == null, "not yet timed out");
        require(tracker.takeDue(id, 1, 1000) == null, "wrong progress cannot take attempt");
        require(tracker.takeDue(id, 0, 1000).equals(pending), "due attempt retains failed path");
        require(tracker.takeDue(id, 0, 1000) == null, "timeout consumed once");
        checkRecovery();
        checkPacing();
        checkAdaptivePacing();
        System.out.println("Sencentra file route failover, cooldown and pacing checks passed");
    }

    private static void checkRecovery() {
        var planner = new FileRoutePlanner();
        String id = UUID.randomUUID().toString();
        Route first = route(A, R, B), shared = route(A, R, S, B);
        planner.update(id, List.of(first, shared));
        planner.refused(id, R, FileRouteRefusal.Reason.UNREACHABLE, first.path());
        require(planner.select(id).equals(shared), "unreachable prefers available alternative");
        var exclusions = planner.exclusions(id);
        require(exclusions.nodes().isEmpty() && exclusions.retryablePaths().equals(List.of(first.path())),
                "unreachable cools only the failed path");
        planner.failed(id, shared.path());
        require(planner.select(id) == null, "cooled routes require a fresh verification");
        planner.update(id, List.of(first));
        require(planner.select(id).equals(first), "verified route recovers before cooldown expires");
        for (var reason : List.of(FileRouteRefusal.Reason.POLICY, FileRouteRefusal.Reason.CAPACITY)) {
            planner.complete(id);
            planner.update(id, List.of(first, shared));
            planner.refused(id, R, reason, first.path());
            planner.failed(id, first.path());
            require(!planner.exclusions(id).retryablePaths().contains(first.path()),
                    "hard refusal cannot become retryable");
            planner.update(id, List.of(first, shared));
            require(planner.select(id) == null, "fresh verification cannot clear hard refusal");
        }
    }

    private static void checkPacing() {
        AtomicLong clock = new AtomicLong();
        var pacer = new RelaySendPacer(clock::get);
        long bytes = pacer.getBytesPerSecond() / 4;
        require(pacer.delayMillis(bytes) == 0, "first frame admitted");
        require(pacer.delayMillis(bytes) == 250, "next frame paced");
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(249));
        require(pacer.delayMillis(bytes) == 1, "remaining delay rounded up");
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
        require(pacer.delayMillis(bytes) == 0, "frame admitted at deadline");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(10));
        require(pacer.delayMillis(bytes) == 0 && pacer.delayMillis(bytes) == 250,
                "idle does not accumulate burst");
        long oldRate = pacer.getBytesPerSecond();
        pacer.setBytesPerSecond(oldRate * 2);
        require(pacer.delayMillis(bytes) == 250, "rate change preserves outstanding deadline");
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(250));
        require(pacer.delayMillis(bytes) == 0 && pacer.delayMillis(bytes) == 125, "new rate applies to next frame");
    }

    private static void checkAdaptivePacing() {
        AtomicLong clock = new AtomicLong();
        var pacer = new RelaySendPacer(clock::get);
        long mib = 1024L * 1024;
        pacer.setBytesPerSecond(8 * mib);
        require(pacer.rateRefused() == 4 * mib, "RATE halves effective rate");
        require(pacer.getBytesPerSecond() == 8 * mib, "configured ceiling unchanged");
        require(pacer.delayMillis(mib) == 0 && pacer.delayMillis(mib) == 250, "reduced pacing");
        for (int i = 0; i < 8; i++)
            require(pacer.acknowledged() == 0, "no recovery before interval");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(2));
        require(pacer.acknowledged() == 4 * mib + mib / 4, "bounded additive recovery");
        clock.addAndGet(TimeUnit.SECONDS.toNanos(10));
        require(pacer.getEffectiveRate() == 4 * mib + mib / 4, "idle cannot increase rate");
        for (int i = 0; i < 3; i++)
            require(pacer.acknowledged() == 0, "recovery requires new ACKs");
        require(pacer.acknowledged() == 4 * mib + mib / 2, "next recovery step");
        pacer.setBytesPerSecond(2 * mib);
        require(pacer.getEffectiveRate() == 2 * mib, "lower ceiling applies immediately");
        for (int i = 0; i < 8; i++)
            pacer.rateRefused();
        require(pacer.getEffectiveRate() == mib / 4, "bounded minimum effective rate");
        require(pacer.rateRefused() == 0, "no change below floor");
        pacer.setBytesPerSecond(8 * mib);
        require(pacer.getEffectiveRate() == mib / 4, "raising ceiling does not reset congestion");
        for (int i = 0; i < 40; i++) {
            clock.addAndGet(TimeUnit.SECONDS.toNanos(2));
            for (int j = 0; j < 4; j++)
                pacer.acknowledged();
        }
        require(pacer.getEffectiveRate() == 8 * mib, "recovery never exceeds ceiling");
        require(pacer.acknowledged() == 0, "no recovery above ceiling");
    }

    private static Route route(String... nodes) {
        long now = System.currentTimeMillis();
        List<String> path = List.of(nodes);
        return new Route(path.getLast(), path.get(1), path, path.size() - 1, now, now + 60_000);
    }

    private static void require(boolean value, String reason) {
        if (!value)
            throw new AssertionError(reason);
    }
}
