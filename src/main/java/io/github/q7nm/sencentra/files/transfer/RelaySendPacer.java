package io.github.q7nm.sencentra.files.transfer;

import io.github.q7nm.sencentra.config.NetworkLimits;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class RelaySendPacer {

    private static final long MIN_EFFECTIVE_RATE = 256L * 1024;
    private static final long RECOVERY_STEP = 256L * 1024;
    private static final long RECOVERY_INTERVAL = TimeUnit.SECONDS.toNanos(2);
    private static final int RECOVERY_ACKS = 4;

    private long bytesPerSecond = NetworkLimits.DEFAULT_RELAY_SEND_BYTES_PER_SECOND;
    private long effectiveRate = bytesPerSecond;
    private long nextRecovery;
    private int recoveryAcks;

    private final LongSupplier clock;
    private long nextSend;

    RelaySendPacer() {
        this(System::nanoTime);
    }

    RelaySendPacer(LongSupplier clock) {
        this.clock = clock;
        nextSend = clock.getAsLong();
    }

    synchronized long getBytesPerSecond() {
        return bytesPerSecond;
    }

    synchronized long getEffectiveRate() {
        return effectiveRate;
    }

    synchronized void setBytesPerSecond(long next) {
        NetworkLimits.validateFileRelayRate(next);
        effectiveRate = effectiveRate == bytesPerSecond ? next : Math.min(effectiveRate, next);
        bytesPerSecond = next;
    }

    synchronized long rateRefused() {
        long previous = effectiveRate;
        effectiveRate = Math.max(MIN_EFFECTIVE_RATE, effectiveRate / 2);
        recoveryAcks = 0;
        nextRecovery = clock.getAsLong() + RECOVERY_INTERVAL;
        return effectiveRate != previous ? effectiveRate : 0;
    }

    synchronized long acknowledged() {
        if (effectiveRate >= bytesPerSecond)
            return 0;
        recoveryAcks = Math.min(RECOVERY_ACKS, recoveryAcks + 1);
        long now = clock.getAsLong();
        if (recoveryAcks < RECOVERY_ACKS || now - nextRecovery < 0)
            return 0;
        effectiveRate = Math.min(bytesPerSecond, effectiveRate + RECOVERY_STEP);
        recoveryAcks = 0;
        nextRecovery = now + RECOVERY_INTERVAL;
        return effectiveRate;
    }

    synchronized long delayMillis(long wireBytes) {
        long now = clock.getAsLong();
        long remaining = nextSend - now;
        if (remaining > 0)
            return (remaining + 999_999) / 1_000_000;
        long rate = effectiveRate;
        long duration = (TimeUnit.SECONDS.toNanos(1) * wireBytes + rate - 1) / rate;
        nextSend = now + duration;
        return 0;
    }
}
