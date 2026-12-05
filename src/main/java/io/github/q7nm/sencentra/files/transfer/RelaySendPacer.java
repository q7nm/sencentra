package io.github.q7nm.sencentra.files.transfer;

import io.github.q7nm.sencentra.config.NetworkLimits;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class RelaySendPacer {

    private volatile long bytesPerSecond = NetworkLimits.DEFAULT_RELAY_SEND_BYTES_PER_SECOND;

    private final LongSupplier clock;
    private long nextSend;

    RelaySendPacer() {
        this(System::nanoTime);
    }

    RelaySendPacer(LongSupplier clock) {
        this.clock = clock;
        nextSend = clock.getAsLong();
    }

    long getBytesPerSecond() {
        return bytesPerSecond;
    }

    void setBytesPerSecond(long next) {
        bytesPerSecond = NetworkLimits.validateFileRelayRate(next);
    }

    long delayMillis(long wireBytes) {
        long now = clock.getAsLong();
        long remaining = nextSend - now;
        if (remaining > 0)
            return (remaining + 999_999) / 1_000_000;
        long rate = bytesPerSecond;
        long duration = (TimeUnit.SECONDS.toNanos(1) * wireBytes + rate - 1) / rate;
        nextSend = now + duration;
        return 0;
    }
}
