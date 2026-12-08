package io.github.q7nm.sencentra.storage.messaging;

import java.util.List;
import java.util.Optional;

import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileOffer;
import io.github.q7nm.sencentra.messaging.model.Message;

public final class MessageRows {

    private MessageRows() {
    }

    public record FileOfferRow(String transferId, String sourceId, String destinationId, FileOffer.State state,
            long sourceRevision, long destinationRevision, boolean sourcePaused, boolean destinationPaused,
            boolean delivered) {

        public boolean paused() {
            return sourcePaused || destinationPaused;
        }
    }

    public record AttachmentRow(byte[] metadata, String sourceId, String destinationId, String state, boolean delivered,
            boolean sourcePaused, boolean destinationPaused, String spoolState, boolean exported, int prefix,
            int selectiveCount, int selectiveLast, long receivedBytes) {

        public AttachmentRow {
            metadata = metadata.clone();
        }

        @Override
        public byte[] metadata() {
            return metadata.clone();
        }

        public long confirmedBytes(FileManifest manifest, boolean outgoing) {
            if (!manifest.sourceId().equals(sourceId) || !manifest.destinationId().equals(destinationId))
                throw new IllegalArgumentException("Invalid attachment participants");
            if (delivered)
                return manifest.size();
            if (!"ACCEPTED".equals(state))
                return 0;
            if (!outgoing) {
                if (receivedBytes < 0 || receivedBytes > manifest.size())
                    throw new IllegalStateException("Invalid received byte count");
                return receivedBytes;
            }
            int chunks = manifest.chunkCount();
            int chunkBytes = FileManifest.CHUNK_BYTES;
            if (prefix < 0 || prefix > chunks || selectiveCount < 0 || selectiveCount > chunks - prefix
                    || (selectiveCount == 0 && selectiveLast != -1)
                    || (selectiveCount > 0 && (selectiveLast < prefix || selectiveLast >= chunks)))
                throw new IllegalStateException("Invalid selective file progress");
            long bytes = Math.min(manifest.size(), (long) prefix * chunkBytes) + (long) selectiveCount * chunkBytes;
            if (selectiveCount > 0 && selectiveLast == chunks - 1)
                bytes -= chunkBytes - manifest.plaintextBytes(selectiveLast);
            if (bytes > manifest.size())
                throw new IllegalStateException("Invalid confirmed byte count");
            return bytes;
        }
    }

    public record HistoryRow(Message message, Optional<Edit> edit, Optional<AttachmentRow> attachment) {
    }

    public record SearchRow(String messageId, String sourceId, String destinationId, long createdAt, String status,
            byte[] payload, byte[] attachment, long revision, byte[] edit) {
    }

    @FunctionalInterface
    public interface ExportVisitor {

        void accept(SearchRow row) throws Exception;
    }

    public record HistorySlice(List<HistoryRow> rows, boolean older, boolean newer, boolean anchorFound) {

        public HistorySlice {
            rows = List.copyOf(rows);
        }
    }

    public enum ConversationState {

        NORMAL, PINNED, ARCHIVED
    }

    public record PendingRead(String messageId, String peerId) {
    }

    public record Edit(long revision, byte[] localPayload) {

        public Edit {
            localPayload = localPayload.clone();
        }

        @Override
        public byte[] localPayload() {
            return localPayload.clone();
        }
    }

    public record ConversationRow(String peerId, String label, HistoryRow lastHistory, long unreadCount, boolean pinned,
            boolean archived) {

    }
}
