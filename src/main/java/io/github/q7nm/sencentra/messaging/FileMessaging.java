package io.github.q7nm.sencentra.messaging;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.crypto.FileProof;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.UUID;

final class FileMessaging {

    private final NodeIdentity identity;
    private final MessageStorage messageStorage;
    private final HistoryEncryptionService historyEncryptionService;
    private final ConversationHistory conversationHistory;
    private final Runnable conversationsChanged;
    private final Runnable fileOffersChanged;

    FileMessaging(NodeIdentity identity, MessageStorage messageStorage,
            HistoryEncryptionService historyEncryptionService, ConversationHistory conversationHistory,
            Runnable conversationsChanged, Runnable fileOffersChanged) {
        this.identity = identity;
        this.messageStorage = messageStorage;
        this.historyEncryptionService = historyEncryptionService;
        this.conversationHistory = conversationHistory;
        this.conversationsChanged = conversationsChanged;
        this.fileOffersChanged = fileOffersChanged;
    }

    void queueFileOffer(FileManifest manifest, byte[] key, String caption, String replyToMessageId,
            boolean forwarded, FileAttachmentMetadata.Presentation presentation) throws Exception {
        if (!identity.nodeId().equals(manifest.sourceId()))
            throw new SecurityException("Wrong file author");
        conversationHistory.validateReplyTarget(manifest.destinationId(), replyToMessageId);
        try (var control = FileControl
                .offer(new FileAttachmentMetadata(manifest, caption, replyToMessageId, forwarded, presentation), key)) {
            queueFileControl(manifest.destinationId(), manifest.transferId(), control);
        }
    }

    void queueFileDecision(String peerId, String transferId, boolean accepted) throws Exception {
        try (var control = FileControl.decision(transferId, accepted)) {
            queueFileControl(peerId, UUID.randomUUID().toString(), control);
        }
    }

    void queueFileLifecycle(String peerId, String transferId, FileControl.Type type, long revision)
            throws Exception {
        try (var control = FileControl.lifecycle(type, transferId, revision)) {
            queueFileControl(peerId, UUID.randomUUID().toString(), control);
        }
    }

    boolean queueFileCompletion(String transferId) throws Exception {
        var row = messageStorage.findFileOffer(transferId).orElseThrow();
        if (!identity.nodeId().equals(row.destinationId()))
            throw new SecurityException("Only recipient may complete file");
        try (var offer = readFileOffer(transferId)) {
            byte[] key = offer.copyKey();
            byte[] proof = null;
            try {
                proof = FileProof.create(offer.manifest(), key, true, -1);
                String id = UUID
                        .nameUUIDFromBytes(("SENCENTRA-FILE-COMPLETE-V1:" + transferId + ":" + identity.nodeId())
                                .getBytes(StandardCharsets.US_ASCII))
                        .toString();
                try (var control = FileControl.completion(transferId, proof)) {
                    return queueFileControl(row.sourceId(), id, control);
                }
            } finally {
                Arrays.fill(key, (byte) 0);
                if (proof != null)
                    Arrays.fill(proof, (byte) 0);
            }
        }
    }

    private boolean queueFileControl(String peerId, String id, FileControl control) throws Exception {
        control.validateFor(id, identity.nodeId(), peerId);
        byte[] plain = control.encode();
        byte[] sealed = null;
        try {
            sealed = historyEncryptionService.encrypt(plain, id, identity.nodeId(), peerId);
            Message queued = new Message(id, identity.nodeId(), peerId, new byte[0], sealed,
                    System.currentTimeMillis(), "QUEUED", false, true);
            if (control.type() == FileControl.Type.COMPLETE) {
                boolean inserted = recordFileCompletion(queued, control);
                if (inserted)
                    fileOffersChanged.run();
                return inserted;
            }
            if (control.type() == FileControl.Type.OFFER) {
                recordAttachmentOffer(queued, control);
                conversationsChanged.run();
            } else if (FileControl.isLifecycle(control.type())) {
                messageStorage.recordFileLifecycle(queued, control.transferId(), control.type(), control.revision());
            } else {
                messageStorage.recordFileDecision(queued, control.transferId(),
                        control.type() == FileControl.Type.ACCEPT);
            }
            fileOffersChanged.run();
            return true;
        } finally {
            Arrays.fill(plain, (byte) 0);
            if (sealed != null)
                Arrays.fill(sealed, (byte) 0);
        }
    }

    boolean recordAttachmentOffer(Message message, FileControl offer) throws Exception {
        byte[] metadata = offer.attachment().encode();
        byte[] sealed = null;
        try {
            sealed = historyEncryptionService.encrypt(metadata, message.messageId(), message.sourceId(),
                    message.destinationId());
            return messageStorage.recordFileOffer(message, offer.manifest().createdAt(), sealed);
        } finally {
            Arrays.fill(metadata, (byte) 0);
            if (sealed != null)
                Arrays.fill(sealed, (byte) 0);
        }
    }

    boolean recordFileCompletion(Message message, FileControl completion) throws Exception {
        var row = messageStorage.findFileOffer(completion.transferId());
        if (row.isEmpty() || ("RECEIVED".equals(message.status())
                && (row.get().delivered()
                        || row.get().state() != FileOffer.State.ACCEPTED)))
            return messageStorage.recordFileCompletion(message, completion.transferId(), -1);
        try (var offer = readFileOffer(completion.transferId())) {
            var manifest = offer.manifest();
            if (!manifest.destinationId().equals(message.sourceId())
                    || !manifest.sourceId().equals(message.destinationId()))
                throw new SecurityException("Invalid file completion participants");
            byte[] key = offer.copyKey();
            byte[] proof = completion.copyProof();
            try {
                if (!FileProof.verify(manifest, key, true, -1, proof))
                    throw new SecurityException("Invalid final file proof");
                return messageStorage.recordFileCompletion(message, completion.transferId(), manifest.chunkCount());
            } finally {
                Arrays.fill(key, (byte) 0);
                Arrays.fill(proof, (byte) 0);
            }
        }
    }

    FileManifest readFileManifest(String transferId) throws Exception {
        var message = messageStorage.findMessageById(transferId).orElseThrow();
        if (!message.fileOffer()) {
            try (var offer = readFileOffer(transferId)) {
                return offer.manifest();
            }
        }
        if (!(identity.nodeId().equals(message.sourceId()) || identity.nodeId().equals(message.destinationId())))
            throw new SecurityException("Foreign attachment");
        var row = messageStorage.findAttachment(transferId).orElseThrow();
        byte[] sealed = row.metadata();
        byte[] plain = null;
        try {
            plain = historyEncryptionService.decrypt(sealed, transferId, message.sourceId(), message.destinationId());
            var manifest = FileAttachmentMetadata.decode(plain).manifest();
            if (!transferId.equals(manifest.transferId()) || !message.sourceId().equals(manifest.sourceId())
                    || !message.destinationId().equals(manifest.destinationId()))
                throw new GeneralSecurityException("Invalid attachment manifest context");
            return manifest;
        } finally {
            Arrays.fill(sealed, (byte) 0);
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
        }
    }

    FileControl readFileOffer(String transferId) throws Exception {
        var row = messageStorage.findFileOffer(transferId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown file offer"));
        var message = messageStorage.findMessageById(transferId).orElseThrow();
        if (!message.control() || !row.sourceId().equals(message.sourceId())
                || !row.destinationId().equals(message.destinationId())
                || !(identity.nodeId().equals(row.sourceId()) || identity.nodeId().equals(row.destinationId()))) {
            throw new SecurityException("Invalid file offer ownership");
        }
        byte[] local = message.localPayload();
        if (local == null)
            throw new IllegalStateException("File key no longer retained");
        byte[] plain = null;
        FileControl control = null;
        try {
            plain = historyEncryptionService.decrypt(local, transferId, row.sourceId(), row.destinationId());
            control = FileControl.decode(plain);
            if (control.type() != FileControl.Type.OFFER)
                throw new SecurityException("Not a file offer");
            control.validateFor(transferId, row.sourceId(), row.destinationId());
            FileControl result = control;
            control = null;
            return result;
        } finally {
            if (control != null)
                control.close();
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
            if (local != null)
                Arrays.fill(local, (byte) 0);
        }
    }

    void wakeAfterResumeReceipt(Message stored) throws Exception {
        if (!stored.control())
            return;
        byte[] sealed = stored.localPayload();
        if (sealed == null)
            return;
        byte[] plain = null;
        try {
            plain = historyEncryptionService.decrypt(sealed, stored.messageId(),
                    stored.sourceId(), stored.destinationId());
            if (!FileControl.matches(plain))
                return;
            try (var control = FileControl.decode(plain)) {
                if (control.type() == FileControl.Type.RESUME
                        && messageStorage.wakeResumedOutgoing(control.transferId(), stored.sourceId(),
                                stored.destinationId(), control.revision())) {
                    fileOffersChanged.run();
                }
            }
        } finally {
            Arrays.fill(sealed, (byte) 0);
            if (plain != null)
                Arrays.fill(plain, (byte) 0);
        }
    }
}
