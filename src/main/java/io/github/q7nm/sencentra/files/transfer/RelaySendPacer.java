package io.github.q7nm.sencentra.files.transfer;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class RelaySendPacer {

    static final long BYTES_PER_SECOND = 7L * 1024 * 1024 / 2;

    private final LongSupplier clock;
    private long nextSend;

    RelaySendPacer() {
        this(System::nanoTime);
    }

    RelaySendPacer(LongSupplier clock) {
        this.clock = clock;
        nextSend = clock.getAsLong();
    }

    long delayMillis(long wireBytes) {
        long now = clock.getAsLong();
        long remaining = nextSend - now;
        if (remaining > 0)
            return (remaining + 999_999) / 1_000_000;
        long duration = (TimeUnit.SECONDS.toNanos(1) * wireBytes + BYTES_PER_SECOND - 1) / BYTES_PER_SECOND;
        nextSend = now + duration;
        return 0;
    }
}
