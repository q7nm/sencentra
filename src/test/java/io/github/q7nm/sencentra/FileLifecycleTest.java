package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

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

@Tag("component")
@Tag("file-lifecycle")
@Timeout(180)
final class FileLifecycleTest {

    private static final String A = "a".repeat(64), B = "b".repeat(64), C = "c".repeat(64);

    @Test
    void persistsTerminalTransferStates(@TempDir Path dir) throws Exception {
        String id = UUID.randomUUID().toString();
        for (Type type : new Type[] { Type.PAUSE, Type.RESUME, Type.CANCEL }) {
            try (var control = FileControl.lifecycle(type, id, 42);
                    var decoded = FileControl.decode(control.encode())) {
                assertTrue(decoded.type() == type && decoded.revision() == 42 && id.equals(decoded.transferId()),
                        "control round trip");
                assertThrows(IOException.class, () -> FileControl.decode(Arrays.copyOf(control.encode(), 27)));
                assertThrows(IllegalArgumentException.class, () -> FileControl.lifecycle(type, id, 0));
            }
        }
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
                    assertTrue(progress.nextOutgoing(A, Long.MAX_VALUE).isPresent(), "accepted transfer ready");

                    messages.recordFileLifecycle(message(null, A, B, true), transfer, Type.PAUSE, 1);
                    messages.recordFileLifecycle(message(null, A, B, true), transfer, Type.RESUME, 2);
                    long retryNow = System.currentTimeMillis();
                    var resumed = progress.nextOutgoing(A, retryNow).orElseThrow();
                    assertTrue(progress.reserveAttempt(resumed, retryNow, retryNow + 30_000), "early resume attempt");
                    assertTrue(progress.nextOutgoing(A, retryNow).isEmpty(), "early chunk has retry delay");
                    assertTrue(!messages.wakeResumedOutgoing(transfer, A, C, 2), "foreign resume acknowledgement");
                    assertTrue(!messages.wakeResumedOutgoing(transfer, A, B, 1), "stale resume acknowledgement");
                    assertTrue(messages.wakeResumedOutgoing(transfer, A, B, 2), "resume receipt wakes sender");
                    assertTrue(progress.nextOutgoing(A, retryNow).isPresent(),
                            "resume receipt did not release retry delay");

                    messages.recordFileLifecycle(message(null, A, B, true), transfer, Type.PAUSE, 3);
                    messages.recordFileLifecycle(message(null, B, A, false), transfer, Type.PAUSE, 2);
                    assertTrue(progress.nextOutgoing(A, Long.MAX_VALUE).isEmpty(), "paused transfer scheduled");
                    assertTrue(new MessageStorage(db).findFileOffer(transfer).orElseThrow().paused(),
                            "pause not durable");
                    messages.recordFileLifecycle(message(null, B, A, false), transfer, Type.RESUME, 1);
                    assertTrue(messages.findFileOffer(transfer).orElseThrow().destinationPaused(),
                            "stale resume applied");
                    messages.recordFileLifecycle(message(null, A, B, true), transfer, Type.RESUME, 4);
                    assertTrue(!messages.wakeResumedOutgoing(transfer, A, B, 4), "receipt overrode remote pause");
                    assertTrue(progress.nextOutgoing(A, Long.MAX_VALUE).isEmpty(), "other side's pause removed");
                    assertThrows(SecurityException.class,
                            () -> messages.recordFileLifecycle(message(null, C, A, false), transfer, Type.CANCEL, 1));
                    messages.recordFileLifecycle(message(null, B, A, false), transfer, Type.RESUME, 3);
                    assertTrue(progress.nextOutgoing(A, Long.MAX_VALUE).isPresent(), "both resumed");
                    assertTrue(spool.discardTerminalTransfers() == 0, "active spool removed");
                    assertTrue(progress.acknowledge(transfer, A, B, 0, 1), "progress before cancellation");
                    var cancel = message(null, B, A, false);
                    assertTrue(messages.recordFileLifecycle(cancel, transfer, Type.CANCEL, 4), "cancel not applied");
                    assertTrue(!messages.recordFileLifecycle(cancel, transfer, Type.CANCEL, 4), "duplicate imported");
                    messages.recordFileLifecycle(message(null, B, A, false), transfer, Type.RESUME, 5);
                    messages.recordFileDecision(message(null, B, A, false), transfer, true);
                    assertTrue(messages.findFileOffer(transfer).orElseThrow().state() == FileOffer.State.CANCELLED,
                            "terminal transfer revived");
                    assertTrue(progress.nextOutgoing(A, Long.MAX_VALUE).isEmpty(), "cancelled transfer scheduled");
                    assertTrue(!progress.acknowledge(transfer, A, B, -1, 1), "cancelled transfer delivered");
                    assertTrue(spool.discardTerminalTransfers() == 1 && spool.usage().transfers() == 0,
                            "cancelled spool not released");
                    assertTrue(Arrays.equals(Files.readAllBytes(source), new byte[] { 1, 2, 3 }), "original removed");

                    var rejected = spool.prepareOutgoing(source, B, "application/octet-stream", FileWorkProgress.NONE);
                    recordOutgoingOffer(messages, rejected.transferId());
                    messages.recordFileDecision(message(null, B, A, false), rejected.transferId(), false);
                    assertTrue(spool.discardTerminalTransfers() == 1, "rejected outgoing spool retained");

                    var completed = spool.prepareOutgoing(source, B, "application/octet-stream", FileWorkProgress.NONE);
                    recordOutgoingOffer(messages, completed.transferId());
                    messages.recordFileDecision(message(null, B, A, false), completed.transferId(), true);
                    assertTrue(progress.acknowledge(completed.transferId(), A, B, 0, 1), "completed chunk");
                    assertTrue(progress.acknowledge(completed.transferId(), A, B, -1, 1), "completed proof");
                    messages.recordFileLifecycle(message(null, B, A, false), completed.transferId(), Type.CANCEL, 1);
                    assertTrue(progress.find(completed.transferId()).orElseThrow().delivered(),
                            "late cancel undid completion");
                    assertTrue(spool.discardTerminalTransfers() == 0, "completed spool removed");
                }
            }
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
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
}
