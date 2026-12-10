package io.github.q7nm.sencentra.files.offline;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.files.offline.FileShardUploader.Outcome;

@Tag("unit")
@Tag("file-placement")
@Timeout(180)
final class FilePlacementRetryTest {

    @Test
    void boundsRetryBackoff() {
        var retry = new FilePlacementRetry();
        long now = System.nanoTime();
        assertTrue(retry.ready("a", now), "new transfer blocked");
        retry.record("a", Outcome.NO_PLAN, now);
        assertTrue(!retry.ready("a", now + seconds(9)), "no-plan retried too early");
        assertTrue(retry.ready("a", now + seconds(10)), "no-plan cooldown did not expire");
        assertTrue(retry.ready("b", now), "unrelated transfer blocked");
        retry.record("a", Outcome.REFUSED, now + seconds(10));
        assertTrue(!retry.ready("a", now + seconds(39)) && retry.ready("a", now + seconds(40)), "refusal cooldown");
        retry.record("b", Outcome.UNCERTAIN, now);
        assertTrue(!retry.ready("b", now + seconds(29)), "uncertain retry too early");
        retry.record("b", Outcome.STORED, now + seconds(1));
        assertTrue(retry.ready("b", now + seconds(1)), "successful placement delayed");
        retry.record("c", Outcome.DEFERRED, now);
        assertTrue(!retry.ready("c", now + seconds(1)) && retry.ready("c", now + seconds(2)), "deferred cooldown");
        retry.cleanup(now + seconds(40));
        assertTrue(retry.ready("a", now + seconds(40)) && retry.ready("c", now + seconds(40)),
                "expired deadlines still block retries");
        for (int i = 0; i < FilePlacementRetry.CAPACITY + 10; i++)
            retry.record("id" + i, Outcome.NO_PLAN, now);
        assertTrue(!retry.ready("id0", now), "first retry deadline lost at capacity");
        assertTrue(!retry.ready("id" + (FilePlacementRetry.CAPACITY - 1), now), "map reached capacity early");
        assertTrue(retry.ready("id" + FilePlacementRetry.CAPACITY, now), "retry map accepted overflow");
        long expiry = now + seconds(10);
        retry.cleanup(expiry);
        String next = "id" + FilePlacementRetry.CAPACITY;
        retry.record(next, Outcome.NO_PLAN, expiry);
        assertTrue(!retry.ready(next, expiry), "expired entries still occupy capacity");
    }

    private static long seconds(long value) {
        return TimeUnit.SECONDS.toNanos(value);
    }
}
