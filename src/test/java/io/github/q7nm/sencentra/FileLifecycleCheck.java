package io.github.q7nm.sencentra;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileProgressStorage;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl.Type;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

public final class FileLifecycleCheck {

    private static final String A = "a".repeat(64), B = "b".repeat(64), C = "c".repeat(64);

    public static void main(String[] args) throws Exception {
        String id = UUID.randomUUID().toString();
        for (Type type : new Type[] { Type.PAUSE, Type.RESUME, Type.CANCEL }) {
            try (var control = FileControl.lifecycle(type, id, 42);
                    var decoded = FileControl.decode(control.encode())) {
                require(decoded.type() == type && decoded.revision() == 42 && id.equals(decoded.transferId()),
                        "control round trip");
                reject(IOException.class, () -> FileControl.decode(Arrays.copyOf(control.encode(), 27)));
                reject(IllegalArgumentException.class, () -> FileControl.lifecycle(type, id, 0));
            }
        }
        var dir = Files.createTempDirectory("sencentra-file-lifecycle-");
        try {
            var db = new DatabaseManager(dir.resolve("test.db"));
            db.initialize();
            var messages = new MessageStorage(db);
            var progress = new FileProgressStorage(db);
            var source = dir.resolve("original.bin");
            Files.write(source, new byte[] { 1, 2, 3 });
            try (var vault = new VaultManager(dir.resolve("test.vault"))) {
                vault.create("test-file-lifecycle-password".toCharArray());
                try (var spool = FileSpool.open(db, A, vault)) {
                    var manifest = spool.prepareOutgoing(source, B, "application/octet-stream", FileWorkProgress.NONE);
                    String transfer = manifest.transferId();
                    recordOutgoingOffer(messages, transfer);
                    messages.recordFileDecision(message(null, B, A, false), transfer, true);
                    require(progress.nextOutgoing(A, Long.MAX_VALUE).isPresent(), "accepted transfer ready");

                    messages.recordFileLifecycle(message(null, A, B, true), transfer, Type.PAUSE, 1);
                    messages.recordFileLifecycle(message(null, A, B, true), transfer, Type.RESUME, 2);
                    long retryNow = System.currentTimeMillis();
                    var resumed = progress.nextOutgoing(A, retryNow).orElseThrow();
                    require(progress.reserveAttempt(resumed, retryNow, retryNow + 30_000), "early resume attempt");
                    require(progress.nextOutgoing(A, retryNow).isEmpty(), "early chunk has retry delay");
                    require(!messages.wakeResumedOutgoing(transfer, A, C, 2), "foreign resume acknowledgement");
                    require(!messages.wakeResumedOutgoing(transfer, A, B, 1), "stale resume acknowledgement");
                    require(messages.wakeResumedOutgoing(transfer, A, B, 2), "resume receipt wakes sender");
                    require(progress.nextOutgoing(A, retryNow).isPresent(),
                            "resume receipt did not release retry delay");

                    messages.recordFileLifecycle(message(null, A, B, true), transfer, Type.PAUSE, 3);
                    messages.recordFileLifecycle(message(null, B, A, false), transfer, Type.PAUSE, 2);
                    require(progress.nextOutgoing(A, Long.MAX_VALUE).isEmpty(), "paused transfer scheduled");
                    require(new MessageStorage(db).findFileOffer(transfer).orElseThrow().paused(), "pause not durable");
                    messages.recordFileLifecycle(message(null, B, A, false), transfer, Type.RESUME, 1);
                    require(messages.findFileOffer(transfer).orElseThrow().destinationPaused(), "stale resume applied");
                    messages.recordFileLifecycle(message(null, A, B, true), transfer, Type.RESUME, 4);
                    require(!messages.wakeResumedOutgoing(transfer, A, B, 4), "receipt overrode remote pause");
                    require(progress.nextOutgoing(A, Long.MAX_VALUE).isEmpty(), "other side's pause removed");
                    reject(SecurityException.class,
                            () -> messages.recordFileLifecycle(message(null, C, A, false), transfer, Type.CANCEL, 1));
                    messages.recordFileLifecycle(message(null, B, A, false), transfer, Type.RESUME, 3);
                    require(progress.nextOutgoing(A, Long.MAX_VALUE).isPresent(), "both resumed");
                    require(spool.discardTerminalTransfers() == 0, "active spool removed");
                    require(progress.acknowledge(transfer, A, B, 0, 1), "progress before cancellation");
                    var cancel = message(null, B, A, false);
                    require(messages.recordFileLifecycle(cancel, transfer, Type.CANCEL, 4), "cancel not applied");
                    require(!messages.recordFileLifecycle(cancel, transfer, Type.CANCEL, 4), "duplicate imported");
                    messages.recordFileLifecycle(message(null, B, A, false), transfer, Type.RESUME, 5);
                    messages.recordFileDecision(message(null, B, A, false), transfer, true);
                    require(messages.findFileOffer(transfer).orElseThrow().state() == FileOffer.State.CANCELLED,
                            "terminal transfer revived");
                    require(progress.nextOutgoing(A, Long.MAX_VALUE).isEmpty(), "cancelled transfer scheduled");
                    require(!progress.acknowledge(transfer, A, B, -1, 1), "cancelled transfer delivered");
                    require(spool.discardTerminalTransfers() == 1 && spool.usage().transfers() == 0,
                            "cancelled spool not released");
                    require(Arrays.equals(Files.readAllBytes(source), new byte[] { 1, 2, 3 }), "original removed");

                    var rejected = spool.prepareOutgoing(source, B, "application/octet-stream", FileWorkProgress.NONE);
                    recordOutgoingOffer(messages, rejected.transferId());
                    messages.recordFileDecision(message(null, B, A, false), rejected.transferId(), false);
                    require(spool.discardTerminalTransfers() == 1, "rejected outgoing spool retained");

                    var completed = spool.prepareOutgoing(source, B, "application/octet-stream", FileWorkProgress.NONE);
                    recordOutgoingOffer(messages, completed.transferId());
                    messages.recordFileDecision(message(null, B, A, false), completed.transferId(), true);
                    require(progress.acknowledge(completed.transferId(), A, B, 0, 1), "completed chunk");
                    require(progress.acknowledge(completed.transferId(), A, B, -1, 1), "completed proof");
                    messages.recordFileLifecycle(message(null, B, A, false), completed.transferId(), Type.CANCEL, 1);
                    require(progress.find(completed.transferId()).orElseThrow().delivered(),
                            "late cancel undid completion");
                    require(spool.discardTerminalTransfers() == 0, "completed spool removed");
                }
            }
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
        System.out.println("Sencentra durable file lifecycle and terminal cleanup checks passed");
    }

    private static void recordOutgoingOffer(MessageStorage storage, String transferId) throws Exception {
        var offer = message(transferId, A, B, true);
        storage.recordFileOffer(offer, offer.createdAt(), null);
    }

    private static Message message(String id, String source, String destination, boolean outgoing) {
        return new Message(id == null ? UUID.randomUUID().toString() : id, source, destination,
                outgoing ? new byte[0] : new byte[] { 1 }, new byte[] { 2 }, System.currentTimeMillis(),
                outgoing ? "QUEUED" : "RECEIVED", false, true);
    }

    private static void require(boolean value, String reason) {
        if (!value)
            throw new AssertionError(reason);
    }

    private static void reject(Class<? extends Exception> expected, Action action) throws Exception {
        try {
            action.run();
        } catch (Exception exception) {
            if (expected.isInstance(exception))
                return;
            throw exception;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    @FunctionalInterface
    private interface Action {

        void run() throws Exception;
    }
}
