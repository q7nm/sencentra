package io.github.q7nm.sencentra.network.dispatch;

import io.github.q7nm.sencentra.network.metrics.TokenBucket;

final class ProfileTrafficBudget {

    private final TokenBucket packets;
    private final TokenBucket bytes;

    ProfileTrafficBudget(TokenBucket packets, TokenBucket bytes) {
        this.packets = packets;
        this.bytes = bytes;
    }

    static ProfileTrafficBudget connection() {
        return new ProfileTrafficBudget(new TokenBucket(8, 2), new TokenBucket(2 * 1024 * 1024, 512 * 1024));
    }

    static ProfileTrafficBudget global() {
        return new ProfileTrafficBudget(new TokenBucket(64, 8), new TokenBucket(8 * 1024 * 1024, 2 * 1024 * 1024));
    }

    boolean admit(int frameBytes) {
        return frameBytes > 0 && packets.tryConsume(1) && bytes.tryConsume(frameBytes);
    }
}
