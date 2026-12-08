package io.github.q7nm.sencentra.messaging;

import java.io.InterruptedIOException;
import java.security.GeneralSecurityException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;

import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.storage.messaging.MessageRows;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

public final class HistorySearch {

    public static final int MAX_RESULTS = 50;
    public static final int MAX_SCANNED = 128;
    private static final int BATCH = 16;
    private static final int PREVIEW_POINTS = 240;
    private final String localId;
    private final MessageStorage storage;
    private final HistoryEncryptionService crypto;

    public HistorySearch(String localId, MessageStorage storage, HistoryEncryptionService crypto) {
        if (localId == null || !NodeIdentity.isCanonicalId(localId))
            throw new IllegalArgumentException("Invalid local node ID");
        this.localId = localId;
        this.storage = Objects.requireNonNull(storage);
        this.crypto = Objects.requireNonNull(crypto);
    }

    public HistorySearchPage search(String peerId, String query, int limit, HistorySearchPage.Cursor before)
            throws Exception {
        if (peerId != null && (!NodeIdentity.isCanonicalId(peerId) || peerId.equals(localId)))
            throw new IllegalArgumentException("Invalid search peer");
        if (query == null || query.isBlank() || query.length() > 256 || limit < 1 || limit > MAX_RESULTS)
            throw new IllegalArgumentException("Invalid history search query or limit");
        String needle = fold(query.strip());
        var hits = new ArrayList<HistorySearchPage.Hit>();
        HistorySearchPage.Cursor cursor = before;
        int scanned = 0;
        while (scanned < MAX_SCANNED && hits.size() < limit) {
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("History search interrupted");
            int batchSize = Math.min(BATCH, MAX_SCANNED - scanned);
            var batch = storage.findSearchRows(localId, peerId, cursor, batchSize);
            if (batch.isEmpty())
                return new HistorySearchPage(hits, null, scanned);
            for (var row : batch) {
                if (Thread.currentThread().isInterrupted())
                    throw new InterruptedIOException("History search interrupted");
                cursor = new HistorySearchPage.Cursor(row.createdAt(), row.messageId());
                scanned++;
                var hit = match(row, needle);
                if (hit != null)
                    hits.add(hit);
                if (hits.size() == limit) {
                    boolean more = row != batch.getLast() || batch.size() == batchSize;
                    return new HistorySearchPage(hits, more ? cursor : null, scanned);
                }
            }
            if (batch.size() < batchSize)
                return new HistorySearchPage(hits, null, scanned);
        }
        return new HistorySearchPage(hits, cursor, scanned);
    }

    private HistorySearchPage.Hit match(MessageRows.SearchRow row, String needle) throws Exception {
        String text = "", fileName = null;
        if (row.attachment() != null) {
            byte[] plain = decrypt(row, row.attachment());
            try {
                var metadata = FileAttachmentMetadata.decode(plain);
                var manifest = metadata.manifest();
                if (!row.messageId().equals(manifest.transferId()) || !row.sourceId().equals(manifest.sourceId())
                        || !row.destinationId().equals(manifest.destinationId()))
                    throw new GeneralSecurityException("Invalid stored attachment context");
                text = metadata.caption();
                fileName = manifest.fileName();
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        }
        if (row.edit() != null) {
            byte[] plain = decrypt(row, row.edit());
            try {
                var edit = MessageContent.decode(plain);
                if (!edit.isEdit() || !row.messageId().equals(edit.editMessageId())
                        || row.revision() != edit.revision())
                    throw new GeneralSecurityException("Invalid stored message edit");
                text = edit.text();
                if (fileName != null)
                    FileAttachmentMetadata.validateCaption(text);
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        } else if (fileName == null) {
            byte[] plain = decrypt(row, row.payload());
            try {
                var content = MessageContent.decode(plain).validateFor(row.messageId());
                if (content.isControl())
                    throw new GeneralSecurityException("Unexpected history control");
                text = content.text();
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        }
        int index = fold(text).indexOf(needle);
        if (index < 0 && (fileName == null || !fold(fileName).contains(needle)))
            return null;
        boolean outgoing = localId.equals(row.sourceId());
        return new HistorySearchPage.Hit(row.messageId(), outgoing ? row.destinationId() : row.sourceId(),
                row.createdAt(), outgoing, row.status(), row.revision(), preview(text, index), fileName);
    }

    private byte[] decrypt(MessageRows.SearchRow row, byte[] encrypted) throws Exception {
        try {
            return crypto.decrypt(encrypted, row.messageId(), row.sourceId(), row.destinationId());
        } finally {
            if (encrypted != null)
                Arrays.fill(encrypted, (byte) 0);
        }
    }

    private static String fold(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static String preview(String text, int index) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFC);
        int safe = Math.min(Math.max(0, index), normalized.length());
        if (safe > 0 && safe < normalized.length() && Character.isLowSurrogate(normalized.charAt(safe)))
            safe--;
        int position = normalized.codePointCount(0, safe);
        int total = normalized.codePointCount(0, normalized.length());
        int start = Math.max(0, position - 60);
        int end = Math.min(total, start + PREVIEW_POINTS);
        return (start > 0 ? "…" : "")
                + normalized.substring(normalized.offsetByCodePoints(0, start), normalized.offsetByCodePoints(0, end))
                + (end < total ? "…" : "");
    }
}
