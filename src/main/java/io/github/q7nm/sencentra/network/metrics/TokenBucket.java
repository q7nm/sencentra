package io.github.q7nm.sencentra.network.metrics;

public final class TokenBucket {

    private final double capacity;
    private double refillPerSecond;
    private double tokens;
    private long updatedAt = System.nanoTime();

    public TokenBucket(double capacity, double refillPerSecond) {
        if (!Double.isFinite(capacity) || !Double.isFinite(refillPerSecond)
                || capacity <= 0 || refillPerSecond <= 0) {
            throw new IllegalArgumentException("Invalid rate limit");
        }
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.tokens = capacity;
    }

    public synchronized void setRefillPerSecond(double next) {
        if (!Double.isFinite(next) || next <= 0)
            throw new IllegalArgumentException("Invalid rate limit");
        refill();
        refillPerSecond = next;
    }

    private void refill() {
        long now = System.nanoTime();
        tokens = Math.min(capacity,
                tokens + Math.max(0, now - updatedAt) / 1_000_000_000.0 * refillPerSecond);
        updatedAt = now;
    }

    public synchronized boolean tryConsume(long amount) {
        if (amount <= 0 || amount > capacity)
            return false;

        refill();
        if (tokens < amount)
            return false;

        tokens -= amount;
        return true;
    }
}
