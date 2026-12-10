package io.github.q7nm.sencentra;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import io.github.q7nm.sencentra.files.crypto.FileChunkCipher;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.model.FileWorkProgress.Phase;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.storage.DatabaseManager;

public final class FileSpoolContentionMeasure {

    private static final String LOCAL = "a".repeat(64);
    private static final String REMOTE = "b".repeat(64);
    private static final String MEDIA = "application/octet-stream";
    private static final int HOLD_MS = 400;
    private static final int TIMEOUT_SECONDS = 180;
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

    private enum Work {

        PREPARE(Phase.HASHING), COPY(Phase.ENCRYPTING), EXPORT(Phase.EXPORTING);

        final Phase phase;

        Work(Phase phase) {
            this.phase = phase;
        }
    }

    private enum Probe {

        READ, APPEND
    }

    public record Timing(double elapsedMillis, long monitorBlockedMillis, long monitorBlockedCount, long startNanos,
            long endNanos) {
    }

    public record Observation(String state, String lockClass, boolean blockedOnSpoolOwnedByWork) {
    }

    public record Sample(String work, String probe, String mode, int repeat, long sourceBytes, Timing idle,
            Timing concurrent, double workMillis, double observedGateMillis, boolean probeStartedBeforeWorkEnd,
            boolean probeCompletedBeforeWorkEnd, Observation gateObservation) {
    }

    private record Incoming(FileManifest manifest, byte[] ciphertext) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4)
            throw new IllegalArgumentException("Expected temporary directory, output file, MiB, repeats");
        Path root = Path.of(args[0]);
        Path output = Path.of(args[1]);
        int mib = Integer.parseInt(args[2]);
        int repeats = Integer.parseInt(args[3]);
        if (mib < 1 || mib > 64 || repeats < 1 || repeats > 10)
            throw new IllegalArgumentException("Invalid measurement size or repeats");
        if (!THREADS.isThreadContentionMonitoringSupported())
            throw new IllegalStateException("Thread contention monitoring is unavailable");
        THREADS.setThreadContentionMonitoringEnabled(true);

        byte[] source = new byte[mib * 1024 * 1024];
        new Random(20261204L).nextBytes(source);
        Path input = root.resolve("source.bin");
        Files.write(input, source);
        String digest = sha256(source);
        Arrays.fill(source, (byte) 0);

        var results = new ArrayList<Sample>();
        for (Work work : Work.values()) {
            for (Probe probe : Probe.values()) {
                results.add(sample(root, input, digest, work, probe, true, 0));
                for (int repeat = 1; repeat <= repeats; repeat++)
                    results.add(sample(root, input, digest, work, probe, false, repeat));
            }
        }
        JsonDecoding.createMapper().writerWithDefaultPrettyPrinter().writeValue(output.toFile(), results);
        System.out.println("FileSpool contention measurements recorded: " + results.size());
    }

    private static Sample sample(Path root, Path input, String digest, Work work, Probe probe, boolean controlled,
            int repeat) throws Exception {
        Path directory = Files.createTempDirectory(root, "spool-");
        try {
            var database = new DatabaseManager(directory.resolve("spool.db"));
            database.initialize();
            byte[] metadataKey = FileChunkCipher.generateKey();
            try (var spool = new FileSpool(database, LOCAL, metadataKey)) {
                Arrays.fill(metadataKey, (byte) 0);
                byte[] small = new byte[FileManifest.CHUNK_BYTES];
                new Random(17L).nextBytes(small);
                FileManifest readFile = spool.prepareOutgoing(small, "read.bin", REMOTE, MEDIA, FileWorkProgress.NONE);
                byte[] expected = spool.readCiphertextBatch(readFile.transferId(), 0, 1).getFirst();
                FileManifest original = work == Work.PREPARE ? null
                        : spool.prepareOutgoing(input, REMOTE, MEDIA, FileWorkProgress.NONE);
                Incoming idleIncoming = probe == Probe.APPEND ? incoming(spool, database, small) : null;
                Incoming concurrentIncoming = probe == Probe.APPEND ? incoming(spool, database, small) : null;
                Arrays.fill(small, (byte) 0);

                Timing idle = timeProbe(() -> performProbe(spool, probe, readFile, expected, idleIncoming));
                if (idleIncoming != null)
                    finishIncoming(spool, idleIncoming);

                var phaseReached = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var probeStarted = new CountDownLatch(1);
                var workThread = new AtomicLong();
                var probeThread = new AtomicLong();
                var gateStart = new AtomicLong();
                var gateEnd = new AtomicLong();
                var workStart = new AtomicLong();
                var workEnd = new AtomicLong();
                FileWorkProgress progress = (phase, done, total) -> {
                    if (phase != work.phase || !gateStart.compareAndSet(0, System.nanoTime()))
                        return;
                    phaseReached.countDown();
                    if (controlled) {
                        try {
                            if (!release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                                throw new IllegalStateException("Measurement gate timed out");
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Measurement gate interrupted", exception);
                        } finally {
                            gateEnd.set(System.nanoTime());
                        }
                    }
                };

                Path exported = directory.resolve("export.bin");
                FileManifest produced;
                Timing concurrent;
                Observation observation = null;
                try (var executor = Executors.newFixedThreadPool(2)) {
                    Future<FileManifest> longWork = executor.submit(() -> {
                        workThread.set(Thread.currentThread().threadId());
                        workStart.set(System.nanoTime());
                        try {
                            return switch (work) {
                                case PREPARE -> spool.prepareOutgoing(input, REMOTE, MEDIA, progress);
                                case COPY ->
                                    spool.copyOutgoing(requireOriginal(original).transferId(), REMOTE, progress);
                                case EXPORT -> {
                                    spool.export(requireOriginal(original).transferId(), exported, progress);
                                    yield requireOriginal(original);
                                }
                            };
                        } finally {
                            workEnd.set(System.nanoTime());
                        }
                    });
                    Future<Timing> shortWork = executor.submit(() -> {
                        if (!phaseReached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                            throw new IllegalStateException("File work did not reach expected phase");
                        probeThread.set(Thread.currentThread().threadId());
                        return timeProbe(() -> {
                            probeStarted.countDown();
                            performProbe(spool, probe, readFile, expected, concurrentIncoming);
                        });
                    });
                    try {
                        if (controlled) {
                            if (!probeStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                                throw new IllegalStateException("Probe did not start");
                            Thread.sleep(HOLD_MS);
                            observation = observe(spool, probeThread.get(), workThread.get());
                        }
                    } finally {
                        release.countDown();
                    }
                    concurrent = shortWork.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    produced = longWork.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                }

                require(produced.sha256().equals(digest), "Work changed the file digest");
                require(spool.snapshot(produced.transferId()).orElseThrow().state() == FileSpool.State.COMPLETE,
                        "Work left an incomplete file");
                spool.verifyComplete(produced.transferId());
                if (work == Work.EXPORT)
                    require(Files.mismatch(input, exported) == -1, "Export contents mismatch");
                if (concurrentIncoming != null)
                    finishIncoming(spool, concurrentIncoming);

                require(spool.discard(readFile.transferId()), "Read fixture not removed");
                require(spool.discard(produced.transferId()), "Work result not removed");
                if (work == Work.COPY)
                    require(spool.discard(requireOriginal(original).transferId()), "Copy fixture not removed");
                var usage = spool.usage();
                require(usage.transfers() == 0 && usage.reservedBytes() == 0 && usage.storedBytes() == 0,
                        "Spool accounting did not return to zero");
                try (var connection = database.getConnection();
                        var statement = connection.createStatement();
                        var rows = statement.executeQuery("SELECT COUNT(*) FROM file_spool_chunks")) {
                    require(rows.next() && rows.getLong(1) == 0, "Orphan file chunks");
                }
                return new Sample(work.name(), probe.name(), controlled ? "CONTROLLED" : "NATURAL", repeat,
                        Files.size(input), idle, concurrent, millis(workEnd.get() - workStart.get()),
                        controlled ? millis(gateEnd.get() - gateStart.get()) : 0,
                        concurrent.startNanos() < workEnd.get(), concurrent.endNanos() < workEnd.get(), observation);
            } finally {
                Arrays.fill(metadataKey, (byte) 0);
            }
        } finally {
            List<Path> paths;
            try (var stream = Files.walk(directory)) {
                paths = stream.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path path : paths)
                Files.delete(path);
        }
    }

    private static FileManifest requireOriginal(FileManifest original) {
        if (original == null)
            throw new IllegalStateException("Missing work fixture");
        return original;
    }

    private static Incoming incoming(FileSpool spool, DatabaseManager database, byte[] plain) throws Exception {
        var manifest = new FileManifest(UUID.randomUUID().toString(), REMOTE, LOCAL, System.currentTimeMillis(),
                "incoming.bin", MEDIA, plain.length, sha256(plain));
        byte[] key = FileChunkCipher.generateKey();
        try (var cipher = new FileChunkCipher(manifest, key)) {
            spool.acceptIncoming(manifest, key);
            FileSpoolFixtures.recordAcceptance(database, manifest);
            return new Incoming(manifest, cipher.encrypt(0, plain));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static void performProbe(FileSpool spool, Probe probe, FileManifest readFile, byte[] expected,
            Incoming incoming) throws Exception {
        if (probe == Probe.READ) {
            require(Arrays.equals(expected, spool.readCiphertextBatch(readFile.transferId(), 0, 1).getFirst()),
                    "Read fixture ciphertext changed");
        } else {
            if (incoming == null)
                throw new IllegalStateException("Missing incoming fixture");
            require(spool.appendIncoming(incoming.manifest().transferId(), 0, incoming.ciphertext()),
                    "New incoming chunk not stored");
        }
    }

    private static void finishIncoming(FileSpool spool, Incoming incoming) throws Exception {
        String id = incoming.manifest().transferId();
        require(!spool.appendIncoming(id, 0, incoming.ciphertext()), "Duplicate incoming chunk inserted");
        spool.complete(id);
        spool.verifyComplete(id);
        require(spool.discard(id), "Incoming fixture not removed");
    }

    @FunctionalInterface
    private interface CheckedOperation {

        void run() throws Exception;
    }

    private static Timing timeProbe(CheckedOperation operation) throws Exception {
        long id = Thread.currentThread().threadId();
        ThreadInfo before = threadInfo(id);
        long start = System.nanoTime();
        operation.run();
        long end = System.nanoTime();
        ThreadInfo after = threadInfo(id);
        return new Timing(millis(end - start), after.getBlockedTime() - before.getBlockedTime(),
                after.getBlockedCount() - before.getBlockedCount(), start, end);
    }

    private static ThreadInfo threadInfo(long id) {
        ThreadInfo info = THREADS.getThreadInfo(id);
        if (info == null || info.getBlockedTime() < 0)
            throw new IllegalStateException("Missing thread contention counters");
        return info;
    }

    private static Observation observe(FileSpool spool, long probe, long owner) {
        ThreadInfo info = threadInfo(probe);
        var lock = info.getLockInfo();
        boolean matches = info.getThreadState() == Thread.State.BLOCKED && info.getLockOwnerId() == owner
                && lock != null && lock.getClassName().equals(FileSpool.class.getName())
                && lock.getIdentityHashCode() == System.identityHashCode(spool);
        return new Observation(info.getThreadState().name(), lock == null ? null : lock.getClassName(), matches);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }

    private static void require(boolean valid, String message) throws IOException {
        if (!valid)
            throw new IOException(message);
    }
}
