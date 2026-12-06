package io.github.q7nm.sencentra.files.transfer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.q7nm.sencentra.concurrent.ShutdownWait;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.storage.FileStoragePolicy;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.MessagingService;
import io.github.q7nm.sencentra.messaging.model.FileAttachment;
import io.github.q7nm.sencentra.protocol.CanonicalUuid;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.storage.directory.ContactStorage;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

public final class FileTransferService implements AutoCloseable {

    private final String localId;
    private final FileSpool spool;
    private final MessageStorage messages;
    private final ContactStorage contacts;
    private final MessagingService messaging;
    private final Runnable changed;
    private final ScheduledExecutorService worker = Executors
            .newSingleThreadScheduledExecutor(task -> ShutdownWait.newWorker(task, "sencentra-file-offers"));
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean closed;
    private int scanOffset;
    private long nextCleanup;

    public FileTransferService(String localId, FileSpool spool, MessageStorage messages, ContactStorage contacts,
            MessagingService messaging, Runnable changed) {
        this.localId = Objects.requireNonNull(localId);
        this.spool = Objects.requireNonNull(spool);
        this.messages = Objects.requireNonNull(messages);
        this.contacts = Objects.requireNonNull(contacts);
        this.messaging = Objects.requireNonNull(messaging);
        this.changed = Objects.requireNonNull(changed);
    }

    public synchronized void recover() throws SQLException {
        ensureOpen();
        spool.discardInterruptedPreparations();
        spool.discardUnpublishedOutgoing();
        maintain(System.currentTimeMillis());
    }

    private void maintain(long now) throws SQLException {
        int changedCount = messages.expireFileOffers(localId, now);
        changedCount += spool.discardTerminalTransfers();
        changedCount += messages.retireTerminalAttachmentKeys(localId, now);
        changedCount += messages.pruneTerminalFileOffers(localId, now);
        changedCount += spool.cleanupExpired(now);
        if (changedCount > 0)
            changed.run();
        nextCleanup = now + 60_000;
    }

    public synchronized void start() {
        ensureOpen();
        if (started.compareAndSet(false, true)) {
            worker.scheduleWithFixedDelay(this::process, 0, 2, TimeUnit.SECONDS);
        }
    }

    public synchronized FileManifest offer(String peerId, Path source) throws Exception {
        return offer(peerId, source, "", null);
    }

    public synchronized FileManifest offer(String peerId, Path source, String caption, String replyToMessageId)
            throws Exception {
        return offer(peerId, source, caption, replyToMessageId, FileWorkProgress.NONE);
    }

    public synchronized FileManifest offer(String peerId, Path source, String caption, String replyToMessageId,
            FileWorkProgress progress) throws Exception {
        validateRecipient(peerId);
        Objects.requireNonNull(progress);
        String mediaType = Files.probeContentType(source);
        if (mediaType == null || !mediaType.matches("[A-Za-z0-9!#$&^_.+\\-]{1,63}/[A-Za-z0-9!#$&^_.+\\-]{1,63}")) {
            mediaType = "application/octet-stream";
        }
        return publish(spool.prepareOutgoing(source, peerId, mediaType, progress), caption, replyToMessageId, progress);
    }

    public synchronized FileManifest offerImage(String peerId, Path source, ImageCompression.Mode mode, String caption,
            String replyToMessageId) throws Exception {
        return offerImage(peerId, source, mode, caption, replyToMessageId, FileWorkProgress.NONE);
    }

    public synchronized FileManifest offerImage(String peerId, Path source, ImageCompression.Mode mode, String caption,
            String replyToMessageId, FileWorkProgress progress) throws Exception {
        validateRecipient(peerId);
        Objects.requireNonNull(mode);
        Objects.requireNonNull(progress);
        if (mode == ImageCompression.Mode.ORIGINAL)
            return offer(peerId, source, caption, replyToMessageId, progress);
        FileWorkProgress.report(progress, FileWorkProgress.Phase.COMPRESSING, 0, -1);
        try (var image = ImageCompression.compress(source)) {
            return publish(spool.prepareOutgoing(image.bytes(), image.fileName(), peerId, image.mediaType(), progress),
                    caption, replyToMessageId, progress, false, FileAttachmentMetadata.Presentation.PHOTO);
        }
    }

    public synchronized FileManifest offerClipboardImage(String peerId, byte[] png, ImageCompression.Mode mode,
            String caption, String replyToMessageId, FileWorkProgress progress) throws Exception {
        validateRecipient(peerId);
        Objects.requireNonNull(mode);
        Objects.requireNonNull(progress);
        if (png == null || png.length < 8 || png.length > ImageCompression.MAX_INPUT_BYTES
                || !Arrays.equals(Arrays.copyOf(png, 8), new byte[] { (byte) 137, 80, 78, 71, 13, 10, 26, 10 }))
            throw new IllegalArgumentException("Invalid clipboard PNG");
        FileWorkProgress.report(progress, FileWorkProgress.Phase.COMPRESSING, 0, -1);
        try (var image = ImageCompression.compress(png, "clipboard.png")) {
            if (mode == ImageCompression.Mode.ORIGINAL)
                return publish(spool.prepareOutgoing(png, "clipboard.png", peerId, "image/png", progress), caption,
                        replyToMessageId, progress);
            return publish(spool.prepareOutgoing(image.bytes(), image.fileName(), peerId, image.mediaType(), progress),
                    caption, replyToMessageId, progress, false, FileAttachmentMetadata.Presentation.PHOTO);
        }
    }

    private void validateRecipient(String peerId) {
        ensureOpen();
        if (peerId == null || !NodeIdentity.isCanonicalId(peerId) || localId.equals(peerId))
            throw new IllegalArgumentException("Invalid file recipient");
    }

    public synchronized FileManifest copyAttachment(String peer, String id, String destination, boolean retry,
            FileWorkProgress progress) throws Exception {
        validateRecipient(destination);
        var original = messaging.messageForCopy(peer, id);
        if (original.attachment() == null)
            throw new IllegalArgumentException("Not a file attachment");
        if (retry && (!peer.equals(destination) || !original.outgoing()
                || !"EXPIRED".equals(original.attachment().state())))
            throw new IllegalArgumentException("Only expired outgoing attachments can be retried");
        var manifest = spool.copyOutgoing(id, destination, progress);
        try {
            messaging.messageForCopy(peer, id);
            return publish(manifest, original.text(), null, progress, !retry || original.forwarded(),
                    original.attachment().presentation());
        } catch (Exception e) {
            try {
                spool.discard(manifest.transferId());
            } catch (SQLException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    private FileManifest publish(FileManifest manifest, String caption, String replyToMessageId,
            FileWorkProgress progress) throws Exception {
        return publish(manifest, caption, replyToMessageId, progress, false,
                FileAttachmentMetadata.Presentation.DOCUMENT);
    }

    private FileManifest publish(FileManifest manifest, String caption, String replyToMessageId,
            FileWorkProgress progress, boolean forwarded, FileAttachmentMetadata.Presentation presentation)
            throws Exception {
        byte[] key = null;
        try {
            FileWorkProgress.report(progress, FileWorkProgress.Phase.PUBLISHING, 0, -1);
            key = spool.copyFileKey(manifest.transferId());
            messaging.queueFileOffer(manifest, key, caption, replyToMessageId, forwarded, presentation);
            return manifest;
        } catch (Exception exception) {
            try {
                spool.discard(manifest.transferId());
            } catch (SQLException cleanup) {
                exception.addSuppressed(cleanup);
            }
            throw exception;
        } finally {
            if (key != null)
                Arrays.fill(key, (byte) 0);
        }
    }

    public synchronized byte[] previewImage(String peer, String transferId) throws Exception {
        return previewImage(peer, transferId, 768);
    }

    public synchronized byte[] previewImage(String peer, String transferId, int maxEdge) throws Exception {
        ensureOpen();
        var original = messaging.messageForCopy(peer, transferId);
        var attachment = original.attachment();
        if (attachment == null || !attachment.localCopyAvailable()
                || (!attachment.outgoing() && !attachment.delivered()))
            throw new IllegalArgumentException("Verified image copy unavailable");
        return spool.previewImage(transferId, maxEdge);
    }

    public Optional<FileAttachment> attachment(String transferId) throws Exception {
        ensureOpen();
        if (transferId == null || !CanonicalUuid.matchesParsed(transferId))
            throw new IllegalArgumentException("Invalid file transfer ID");
        return messaging.findFileAttachment(transferId);
    }

    public synchronized List<FileOffer> list(int limit, int offset) throws Exception {
        ensureOpen();
        var result = new ArrayList<FileOffer>();
        for (var row : messages.findFileOffers(localId, false, limit, offset)) {
            result.add(new FileOffer(messaging.readFileManifest(row.transferId()), row.state(),
                    localId.equals(row.sourceId()), row.paused()));
        }
        return List.copyOf(result);
    }

    public synchronized boolean decide(String transferId, boolean accepted) throws Exception {
        ensureOpen();
        if (messages.expireFileOffers(localId, System.currentTimeMillis()) > 0) {
            spool.discardTerminalTransfers();
            changed.run();
        }
        var row = messages.findFileOffer(transferId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown file offer"));
        if (!localId.equals(row.destinationId()))
            throw new SecurityException("Only recipient can decide");
        if (row.state() != FileOffer.State.PENDING) {
            if ((row.state() == FileOffer.State.ACCEPTED) == accepted)
                return false;
            throw new IllegalStateException("File offer already decided");
        }
        if (accepted) {
            try (var offer = messaging.readFileOffer(transferId)) {
                byte[] key = offer.copyKey();
                try {
                    spool.acceptIncoming(offer.manifest(), key);
                } finally {
                    Arrays.fill(key, (byte) 0);
                }
            }
        }
        messaging.queueFileDecision(row.sourceId(), transferId, accepted);
        if (!accepted)
            spool.discard(transferId);
        return true;
    }

    public synchronized boolean lifecycle(String transferId, FileControl.Type type) throws Exception {
        ensureOpen();
        if (!FileControl.isLifecycle(type))
            throw new IllegalArgumentException("Invalid lifecycle command");
        var row = messages.findFileOffer(transferId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown file offer"));
        boolean outgoing = localId.equals(row.sourceId());
        if (!outgoing && !localId.equals(row.destinationId()))
            throw new SecurityException("Foreign file");
        if (row.delivered() || row.state() == FileOffer.State.CANCELLED || row.state() == FileOffer.State.REJECTED
                || row.state() == FileOffer.State.EXPIRED)
            return false;
        if (type != FileControl.Type.CANCEL) {
            if (row.state() != FileOffer.State.ACCEPTED)
                throw new IllegalStateException("File not accepted");
            if ((outgoing ? row.sourcePaused() : row.destinationPaused()) == (type == FileControl.Type.PAUSE))
                return false;
        }
        long revision = Math.incrementExact(outgoing ? row.sourceRevision() : row.destinationRevision());
        messaging.queueFileLifecycle(outgoing ? row.destinationId() : row.sourceId(), transferId, type, revision);
        if (type == FileControl.Type.CANCEL)
            spool.discardTerminalTransfers();
        changed.run();
        return true;
    }

    public synchronized boolean removeLocalCopy(String transferId) throws Exception {
        ensureOpen();
        var row = messages.findFileOffer(transferId).orElse(null);
        if (row != null && !row.delivered()
                && (row.state() == FileOffer.State.PENDING || row.state() == FileOffer.State.ACCEPTED))
            return lifecycle(transferId, FileControl.Type.CANCEL);
        boolean removed = messages.removeDeliveredFileCopy(localId, transferId);
        if (removed) {
            messaging.notifyConversationsChanged();
            changed.run();
        }
        return removed;
    }

    public synchronized FileStoragePolicy policy() throws SQLException {
        ensureOpen();
        return spool.policy();
    }

    public synchronized void setPolicy(FileStoragePolicy policy) throws SQLException {
        ensureOpen();
        spool.setPolicy(policy);
        changed.run();
    }

    public synchronized FileStoragePolicy configureStorage(long quotaBytes, long retentionMillis) throws SQLException {
        var old = policy();
        if (quotaBytes < -1 || retentionMillis < -1)
            throw new IllegalArgumentException("Invalid local storage settings");
        var next = new FileStoragePolicy(old.autoAcceptBytes(), quotaBytes == -1 ? old.quotaBytes() : quotaBytes,
                retentionMillis == -1 ? old.retentionMillis() : retentionMillis);
        setPolicy(next);
        return next;
    }

    public synchronized FileSpool.Usage usage() throws SQLException {
        ensureOpen();
        return spool.usage();
    }

    private synchronized void process() {
        if (closed)
            return;
        try {
            long now = System.currentTimeMillis();
            if (now >= nextCleanup)
                maintain(now);
            else if (spool.discardTerminalTransfers() + messages.retireTerminalAttachmentKeys(localId, now) > 0)
                changed.run();
            var pending = messages.findFileOffers(localId, true, 64, scanOffset);
            scanOffset = pending.size() < 64 ? 0 : scanOffset + pending.size();
            for (var row : pending) {
                if (closed)
                    return;
                if (contacts.find(row.sourceId()).isEmpty())
                    continue;
                try (var offer = messaging.readFileOffer(row.transferId())) {
                    if (spool.policy().shouldAutoAccept(offer.manifest(), true)) {
                        try {
                            decide(row.transferId(), true);
                        } catch (IOException capacity) {
                        }
                    }
                }
            }
        } catch (Exception exception) {
            if (!closed)
                System.err.println("[sencentra] File offer processing failed: " + exception.getMessage());
        }
    }

    private void ensureOpen() {
        if (closed)
            throw new IllegalStateException("File transfer service is closed");
    }

    public void stop() {
        closed = true;
        worker.shutdownNow();
    }

    @Override
    public void close() {
        ShutdownWait.requireExternalThread();
        stop();
        ShutdownWait.finish("file offer worker", ShutdownWait.executor(worker));
        synchronized (this) {
            spool.close();
        }
    }
}
