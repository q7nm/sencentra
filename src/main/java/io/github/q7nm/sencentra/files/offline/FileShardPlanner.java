package io.github.q7nm.sencentra.files.offline;

import io.github.q7nm.sencentra.files.shard.FileShardHeader;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.protocol.payload.storage.StorageCapacityPayload;

public final class FileShardPlanner {

    public static final long MIN_RETENTION = 60_000;
    public static final long LEASE_MARGIN = 5_000;
    public static final int MAX_CANDIDATES = 8;

    public record Candidate(String relayId, StorageCapacityPayload capacity) {

        public Candidate {
            if (relayId == null || !NodeIdentity.isCanonicalId(relayId))
                throw new IllegalArgumentException("Invalid relay ID");
            Objects.requireNonNull(capacity);
        }
    }

    public record Plan(String relayId, FileShardHeader.Range range, long retentionMillis, boolean replica) {
    }

    private FileShardPlanner() {
    }

    public static Optional<Plan> choose(FileManifest manifest, BitSet confirmed,
            List<FileShardPlacementStorage.Placement> placements, List<Candidate> candidates, long now) {
        Objects.requireNonNull(manifest);
        Objects.requireNonNull(confirmed);
        int chunks = manifest.chunkCount();
        if (confirmed.length() > chunks || candidates.size() > MAX_CANDIDATES || now <= 0)
            throw new IllegalArgumentException("Invalid planning context");
        if (chunks == 0 || confirmed.cardinality() == chunks)
            return Optional.empty();
        int[] occupied = new int[chunks], stored = new int[chunks];
        var byRelay = new HashMap<String, BitSet>();
        var allocated = new HashMap<String, Long>();
        for (var placement : placements) {
            var h = placement.header();
            if (!manifest.transferId().equals(h.transferId()) || !manifest.sourceId().equals(h.sourceId())
                    || !manifest.destinationId().equals(h.destinationId()) || h.range().fileBytes() != manifest.size())
                throw new IllegalArgumentException("Foreign placement");
            if (placement.retryAfter() <= now)
                continue;
            byRelay.computeIfAbsent(h.relayId(), _ -> new BitSet(chunks)).set(h.range().firstChunk(),
                    h.range().endExclusive());
            allocated.merge(h.relayId(), h.range().objectBytes(),
                    (left, right) -> Objects.requireNonNull(left) + Objects.requireNonNull(right));
            for (int i = h.range().firstChunk(); i < h.range().endExclusive(); i++) {
                occupied[i]++;
                if (placement.state() == FileShardPlacementStorage.State.STORED && h.expiresAt() > now)
                    stored[i]++;
            }
        }

        boolean primaryComplete = true;
        for (int i = 0; i < chunks; i++) {
            if (!confirmed.get(i) && stored[i] == 0) {
                primaryComplete = false;
                break;
            }
        }
        int target = primaryComplete ? 1 : 0;
        var seen = new HashSet<String>();
        var ranked = new ArrayList<Candidate>();
        for (var candidate : candidates) {
            if (!seen.add(candidate.relayId()))
                throw new IllegalArgumentException("Duplicate relay candidate");
            if (!candidate.relayId().equals(manifest.sourceId())
                    && !candidate.relayId().equals(manifest.destinationId())
                    && candidate.capacity().availableSlots() > 0
                    && candidate.capacity().maxRetentionMillis() >= MIN_RETENTION + LEASE_MARGIN)
                ranked.add(candidate);
        }
        ranked.sort(Comparator.comparingLong((Candidate c) -> allocated.getOrDefault(c.relayId(), 0L))
                .thenComparing(Comparator.comparingLong((Candidate c) -> c.capacity().availableFileBytes()).reversed())
                .thenComparing((Candidate candidate) -> Objects.requireNonNull(candidate).relayId()));

        for (int first = 0; first < chunks; first++) {
            if (confirmed.get(first) || occupied[first] != target)
                continue;
            for (var candidate : ranked) {
                int count = 0;
                BitSet onRelay = byRelay.get(candidate.relayId());
                for (int i = first; i < chunks && count < FileShardHeader.MAX_CHUNKS; i++) {
                    if (confirmed.get(i) || occupied[i] != target || (onRelay != null && onRelay.get(i)))
                        break;
                    var range = new FileShardHeader.Range(manifest.size(), first, count + 1);
                    if (range.objectBytes() > candidate.capacity().availableFileBytes())
                        break;
                    count++;
                }
                if (count > 0)
                    return Optional.<Plan>of(new Plan(candidate.relayId(),
                            new FileShardHeader.Range(manifest.size(), first, count),
                            Math.min(FileShardHeader.DEFAULT_RETENTION, candidate.capacity().maxRetentionMillis()),
                            primaryComplete));
            }
        }
        return Optional.empty();
    }
}
