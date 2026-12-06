package io.github.q7nm.sencentra.files.offline;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class FilePlacementRetry {

    static final int CAPACITY = 4096;
    private final Map<String, Long> deadlines = new HashMap<>();

    void cleanup(long now) {
        deadlines.entrySet().removeIf(entry -> entry.getValue() - now <= 0);
    }

    boolean ready(String transferId, long now) {
        Long deadline = deadlines.get(transferId);
        return deadline == null || deadline - now <= 0;
    }

    void record(String transferId, FileShardUploader.Outcome outcome, long now) {
        long seconds = switch (outcome) {
            case STORED -> 0;
            case DEFERRED -> 2;
            case NO_PLAN -> 10;
            case REFUSED, UNCERTAIN -> 30;
        };
        if (seconds == 0) {
            deadlines.remove(transferId);
            return;
        }
        cleanup(now);
        if (deadlines.size() >= CAPACITY && !deadlines.containsKey(transferId))
            return;
        deadlines.put(transferId, now + TimeUnit.SECONDS.toNanos(seconds));
    }

    int size() {
        return deadlines.size();
    }
}
