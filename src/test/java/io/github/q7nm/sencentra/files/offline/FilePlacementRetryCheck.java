package io.github.q7nm.sencentra.files.offline;

import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.files.offline.FileShardUploader.Outcome;

public final class FilePlacementRetryCheck {

    public static void main(String[] args) {
        var retry = new FilePlacementRetry();
        long now = System.nanoTime();
        require(retry.ready("a", now), "new transfer blocked");
        retry.record("a", Outcome.NO_PLAN, now);
        require(!retry.ready("a", now + seconds(9)), "no-plan retried too early");
        require(retry.ready("a", now + seconds(10)), "no-plan cooldown did not expire");
        require(retry.ready("b", now), "unrelated transfer blocked");
        retry.record("a", Outcome.REFUSED, now + seconds(10));
        require(!retry.ready("a", now + seconds(39)) && retry.ready("a", now + seconds(40)), "refusal cooldown");
        retry.record("b", Outcome.UNCERTAIN, now);
        require(!retry.ready("b", now + seconds(29)), "uncertain retry too early");
        retry.record("b", Outcome.STORED, now + seconds(1));
        require(retry.ready("b", now + seconds(1)), "successful placement delayed");
        retry.record("c", Outcome.DEFERRED, now);
        require(!retry.ready("c", now + seconds(1)) && retry.ready("c", now + seconds(2)), "deferred cooldown");
        retry.cleanup(now + seconds(40));
        require(retry.ready("a", now + seconds(40)) && retry.ready("c", now + seconds(40)),
                "expired deadlines still block retries");
        for (int i = 0; i < FilePlacementRetry.CAPACITY + 10; i++)
            retry.record("id" + i, Outcome.NO_PLAN, now);
        require(!retry.ready("id0", now), "first retry deadline lost at capacity");
        require(!retry.ready("id" + (FilePlacementRetry.CAPACITY - 1), now), "map reached capacity early");
        require(retry.ready("id" + FilePlacementRetry.CAPACITY, now), "retry map accepted overflow");
        long expiry = now + seconds(10);
        retry.cleanup(expiry);
        String next = "id" + FilePlacementRetry.CAPACITY;
        retry.record(next, Outcome.NO_PLAN, expiry);
        require(!retry.ready(next, expiry), "expired entries still occupy capacity");
        System.out.println("Sencentra bounded offline file placement retry checks passed");
    }

    private static long seconds(long value) {
        return TimeUnit.SECONDS.toNanos(value);
    }

    private static void require(boolean value, String reason) {
        if (!value)
            throw new AssertionError(reason);
    }
}
