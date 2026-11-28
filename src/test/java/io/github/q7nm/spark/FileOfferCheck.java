package io.github.q7nm.spark;

import io.github.q7nm.spark.files.crypto.FileManifest;
import io.github.q7nm.spark.files.crypto.FileChunkCipher;
import io.github.q7nm.spark.files.model.FileOffer;
import io.github.q7nm.spark.files.model.FileAttachmentMetadata;
import io.github.q7nm.spark.files.storage.FileStoragePolicy;
import io.github.q7nm.spark.messaging.model.Message;
import io.github.q7nm.spark.protocol.payload.files.FileControl;
import io.github.q7nm.spark.storage.DatabaseManager;
import io.github.q7nm.spark.storage.messaging.MessageStorage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

public final class FileOfferCheck {

    public static void main(String[] args) throws Exception {
        String a = "a".repeat(64);
        String b = "b".repeat(64);
        String c = "c".repeat(64);
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        var manifest = new FileManifest(id, a, b, now, "test.bin", "application/octet-stream", 1,
                "1".repeat(64));
        byte[] key = FileChunkCipher.generateKey();
        String replyId = UUID.randomUUID().toString();
        var metadata = new FileAttachmentMetadata(manifest,"Пример вложения",replyId);
        try (var offer = FileControl.offer(metadata, key)) {
            byte[] encoded = offer.encode();
            check(FileControl.matches(encoded), "offer discriminator");
            try (var decoded = FileControl.decode(encoded)) {
                check(decoded.type() == FileControl.Type.OFFER && manifest.equals(decoded.manifest()),
                        "offer round trip");
                check(Arrays.equals(key, decoded.copyKey()), "offer key mismatch");
                check(metadata.equals(decoded.attachment()), "attachment caption/reply round trip");
                check(metadata.equals(FileAttachmentMetadata.decode(metadata.encode())), "metadata round trip");
                reject(IOException.class, () -> FileAttachmentMetadata.decode(Arrays.copyOf(metadata.encode(),metadata.encode().length+1)));
                reject(IllegalArgumentException.class, () -> new FileAttachmentMetadata(manifest,"x".repeat(4097),null));
                reject(IllegalArgumentException.class, () -> new FileAttachmentMetadata(manifest,"",id));
                decoded.validateFor(id, a, b);
                reject(SecurityException.class, () -> decoded.validateFor(id, c, b));
                reject(SecurityException.class, () -> decoded.validateFor(UUID.randomUUID().toString(), a, b));
            }
            reject(IOException.class, () -> FileControl.decode(Arrays.copyOf(encoded, 8)));
            Arrays.fill(encoded, (byte) 0);
        } finally {
            Arrays.fill(key, (byte) 0);
        }

        try (var decision = FileControl.decision(id, true);
                var decoded = FileControl.decode(decision.encode())) {
            check(decoded.type() == FileControl.Type.ACCEPT && id.equals(decoded.transferId()),
                    "accept round trip");
            reject(SecurityException.class, () -> decoded.validateFor(id, b, a));
            reject(IOException.class, () -> FileControl.decode(Arrays.copyOf(decision.encode(), 21)));
        }
        try (var decision = FileControl.decision(id, false);
                var decoded = FileControl.decode(decision.encode())) {
            check(decoded.type() == FileControl.Type.REJECT, "reject round trip");
        }
        var policy = FileStoragePolicy.defaults();
        check(policy.shouldAutoAccept(manifest, true) && !policy.shouldAutoAccept(manifest, false),
                "saved contacts only");
        var large = new FileManifest(UUID.randomUUID().toString(), a, b, now, "large.bin",
                "application/octet-stream", 25 * FileStoragePolicy.MIB + 1, "1".repeat(64));
        check(!policy.shouldAutoAccept(large, true), "large file automatically accepted");

        Path directory = Files.createTempDirectory("spark-file-offer-check-");
        try {
            var database = new DatabaseManager(directory.resolve("test.db"));
            database.initialize();
            var messages = new MessageStorage(database);
            var incoming = control(id, a, b, now, false);
            check(messages.recordFileOffer(incoming, now, new byte[]{3}), "offer import failed");
            check(!messages.recordFileOffer(incoming, now, new byte[]{4}), "duplicate offer imported");
            check(messages.findAttachment(id).orElseThrow().metadata()[0]==3,"duplicate changed metadata");
            var visible=messages.findMessageById(id).orElseThrow();
            check(visible.control() && visible.fileOffer() && visible.visible() && visible.unread(),"attachment visibility");
            check(messages.findConversations(b,50,0).getFirst().unreadCount()==1,"attachment unread summary");
            check(messages.markRead(b,a,java.util.List.of(id))==1,"attachment mark read");
            check(messages.findPendingRead(b).orElseThrow().messageId().equals(id),"attachment read receipt pending");
            check(messages.queueReadReceipt(id,control(UUID.randomUUID().toString(),b,a,now,true)),"attachment read receipt queue");
            check(messages.findFileOffer(id).orElseThrow().state() == FileOffer.State.PENDING, "offer not pending");
            var fake = control(UUID.randomUUID().toString(), c, a, now, false);
            reject(SecurityException.class, () -> messages.recordFileDecision(fake, id, true));
            check(messages.findMessageById(fake.messageId()).isEmpty(), "foreign decision retained");
            var accept = control(UUID.randomUUID().toString(), b, a, now, true);
            check(messages.recordFileDecision(accept, id, true), "accept failed");
            check(messages.findFileOffer(id).orElseThrow().state() == FileOffer.State.ACCEPTED, "accept not persisted");
            var reject = control(UUID.randomUUID().toString(), b, a, now, false);
            reject(SecurityException.class, () -> messages.recordFileDecision(reject, id, false));
            check(messages.findMessageById(reject.messageId()).isEmpty(), "contradicting decision retained");
            var history=messages.findMessagesWithPeer(b,a,50,0);
            check(history.size()==1 && history.getFirst().fileOffer() && !history.getFirst().unread(),"file history includes hidden controls");
            check(messages.findAttachment(id).orElseThrow().state().equals("ACCEPTED"),"attachment state");
            check(messages.findFileOffers(b, true, 64, 0).isEmpty(), "accepted offer still pending");
            String outgoingId = UUID.randomUUID().toString();
            check(messages.recordFileOffer(control(outgoingId, b, a, now, true),now,new byte[]{3}), "outgoing offer not queued");
            var remoteReject = control(UUID.randomUUID().toString(), a, b, now, false);
            check(messages.recordFileDecision(remoteReject, outgoingId, false), "remote rejection failed");
            check(!messages.recordFileDecision(remoteReject, outgoingId, false), "duplicate decision imported");
            check(messages.findFileOffer(outgoingId).orElseThrow().state() == FileOffer.State.REJECTED,
                    "rejection not persisted");
            try(var connection=database.getConnection();var statement=connection.prepareStatement(
                    "DELETE FROM file_offers WHERE transfer_id=?")){
                statement.setString(1,outgoingId);
                statement.executeUpdate();
            }
            check(messages.findAttachment(outgoingId).orElseThrow().state().equals("REJECTED"),"archived state lost");
            check(messages.findMessagesWithPeer(b,a,50,0).size()==2,"attachment lost after pruning");

            String earlyId=UUID.randomUUID().toString();
            check(messages.importDeletion(control(UUID.randomUUID().toString(),a,b,now,false),earlyId),"early deletion");
            check(!messages.recordFileOffer(control(earlyId,a,b,now,false),now,new byte[]{3}),"deleted offer revived");
            check(messages.findMessageById(earlyId).orElseThrow().deleted(),"missing attachment tombstone");
            check(messages.findAttachment(earlyId).isEmpty() && messages.findFileOffer(earlyId).isEmpty(),"early deletion retained file");
            check(!messages.recordFileOffer(control(earlyId,a,b,now,false),now,new byte[]{3}),"replayed offer revived");
            check(messages.recordFileDecision(control(UUID.randomUUID().toString(),b,a,now,false),earlyId,true),"late decision not deduplicated");
            check(messages.findFileOffer(earlyId).isEmpty(),"late decision revived offer");
            check(messages.importDeletion(control(UUID.randomUUID().toString(),a,b,now,false),id),"known file deletion");
            check(messages.findMessageById(id).orElseThrow().deleted() && messages.findAttachment(id).isEmpty()
                    && messages.findFileOffer(id).isEmpty(),"file deletion did not erase state");
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
        System.out.println("SPARK authenticated file offer component checks passed");
    }

    private static Message control(String id, String source, String destination, long now, boolean outgoing) {
        return new Message(id, source, destination, outgoing ? new byte[0] : new byte[]{1},
                new byte[]{2}, now, outgoing ? "QUEUED" : "RECEIVED", false, true);
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    private static void reject(Class<? extends Exception> expected, Action action) throws Exception {
        try {
            action.run();
        } catch (Exception exception) {
            if (expected.isInstance(exception)) return;
            throw exception;
        }
        throw new AssertionError("Expected " + expected.getSimpleName());
    }

    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }
}
