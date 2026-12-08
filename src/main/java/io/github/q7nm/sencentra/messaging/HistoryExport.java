package io.github.q7nm.sencentra.messaging;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.json.JsonMapper;

import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.storage.messaging.MessageRows;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

public final class HistoryExport {

    public enum Format {

        TXT, JSON
    }

    public record Result(Path path, long messages) {
    }

    private record Attachment(String fileName, String mediaType, long size, String presentation) {
    }

    private record Entry(String id, String source, String destination, long createdAt, String status, String text,
            String replyTo, long revision, Attachment attachment, boolean forwarded) {
    }

    private final String localId;
    private final MessageStorage storage;
    private final HistoryEncryptionService crypto;

    public HistoryExport(String localId, MessageStorage storage, HistoryEncryptionService crypto) {
        if (localId == null || !NodeIdentity.isCanonicalId(localId))
            throw new IllegalArgumentException("Invalid local node ID");
        this.localId = localId;
        this.storage = Objects.requireNonNull(storage);
        this.crypto = Objects.requireNonNull(crypto);
    }

    public Result export(String peerId, Path requested, Format format, boolean confirmPlaintext) throws Exception {
        if (!confirmPlaintext)
            throw new IllegalArgumentException("Plaintext export requires explicit confirmation");
        if (peerId == null || !NodeIdentity.isCanonicalId(peerId) || localId.equals(peerId))
            throw new IllegalArgumentException("Invalid export peer");
        Objects.requireNonNull(format);
        Path destination = Objects.requireNonNull(requested).toAbsolutePath().normalize();
        if (destination.getParent() == null
                || !destination.getFileName().toString().endsWith(format == Format.TXT ? ".txt" : ".json"))
            throw new IOException("Filename must match export format");
        Path parent = destination.getParent().toRealPath();
        destination = parent.resolve(destination.getFileName());
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS))
            throw new FileAlreadyExistsException(destination.toString());
        Path temporary = Files.getFileStore(parent).supportsFileAttributeView("posix")
                ? Files.createTempFile(parent, ".sencentra-export-", ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(parent, ".sencentra-export-", ".tmp");
        long count;
        try {
            count = format == Format.JSON ? writeJson(peerId, temporary) : writeText(peerId, temporary);
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("History export interrupted");
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            if (Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("History export interrupted");
            Files.createLink(destination, temporary);
            return new Result(destination, count);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private Entry decode(MessageRows.SearchRow row) throws Exception {
        byte[] plain = null;
        try {
            String text, reply;
            boolean forwarded;
            Attachment file = null;
            if (row.attachment() != null) {
                plain = crypto.decrypt(row.attachment(), row.messageId(), row.sourceId(), row.destinationId());
                var metadata = FileAttachmentMetadata.decode(plain);
                var manifest = metadata.manifest();
                if (!row.messageId().equals(manifest.transferId()) || !row.sourceId().equals(manifest.sourceId())
                        || !row.destinationId().equals(manifest.destinationId()))
                    throw new GeneralSecurityException("Invalid stored attachment context");
                text = metadata.caption();
                reply = metadata.replyToMessageId();
                forwarded = metadata.forwarded();
                file = new Attachment(manifest.fileName(), manifest.mediaType(), manifest.size(),
                        metadata.presentation().name());
            } else {
                plain = crypto.decrypt(row.payload(), row.messageId(), row.sourceId(), row.destinationId());
                var content = MessageContent.decode(plain).validateFor(row.messageId());
                if (content.isControl())
                    throw new GeneralSecurityException("Unexpected history control");
                text = content.text();
                reply = content.replyToMessageId();
                forwarded = content.forwarded();
            }
            Arrays.fill(plain, (byte) 0);
            plain = null;
            if (row.edit() != null) {
                plain = crypto.decrypt(row.edit(), row.messageId(), row.sourceId(), row.destinationId());
                var edit = MessageContent.decode(plain);
                if (!edit.isEdit() || !row.messageId().equals(edit.editMessageId())
                        || edit.revision() != row.revision())
                    throw new GeneralSecurityException("Invalid stored message edit");
                text = edit.text();
                if (file != null)
                    FileAttachmentMetadata.validateCaption(text);
            }
            return new Entry(row.messageId(), row.sourceId(), row.destinationId(), row.createdAt(), row.status(), text,
                    reply, row.revision(), file, forwarded);
        } finally {
            wipe(plain);
            wipe(row.payload());
            wipe(row.attachment());
            wipe(row.edit());
        }
    }

    private static void wipe(byte[] value) {
        if (value != null)
            Arrays.fill(value, (byte) 0);
    }

    private long writeJson(String peer, Path path) throws Exception {
        long[] count = { 0 };
        try (var output = new BufferedOutputStream(Files.newOutputStream(path));
                var json = new JsonMapper().createGenerator(output)) {
            json.writeStartObject();
            json.writeNumberProperty("version", 1);
            json.writeStringProperty("localNodeId", localId);
            json.writeStringProperty("peerNodeId", peer);
            json.writeStringProperty("exportedAt", Instant.now().toString());
            json.writeArrayPropertyStart("messages");
            storage.visitExportRows(localId, peer, row -> {
                writeEntry(json, decode(row));
                count[0]++;
            });
            json.writeEndArray();
            json.writeNumberProperty("messageCount", count[0]);
            json.writeEndObject();
        }
        return count[0];
    }

    private static void writeEntry(JsonGenerator json, Entry entry) throws IOException {
        json.writeStartObject();
        json.writeStringProperty("messageId", entry.id());
        json.writeStringProperty("sourceId", entry.source());
        json.writeStringProperty("destinationId", entry.destination());
        json.writeStringProperty("createdAt", Instant.ofEpochMilli(entry.createdAt()).toString());
        json.writeStringProperty("status", entry.status());
        json.writeStringProperty("text", entry.text());
        json.writeStringProperty("replyToMessageId", entry.replyTo());
        json.writeNumberProperty("revision", entry.revision());
        json.writeBooleanProperty("forwarded", entry.forwarded());
        if (entry.attachment() != null) {
            json.writeObjectPropertyStart("attachment");
            json.writeStringProperty("fileName", entry.attachment().fileName());
            json.writeStringProperty("mediaType", entry.attachment().mediaType());
            json.writeNumberProperty("size", entry.attachment().size());
            json.writeStringProperty("presentation", entry.attachment().presentation());
            json.writeEndObject();
        }
        json.writeEndObject();
    }

    private long writeText(String peer, Path path) throws Exception {
        long[] count = { 0 };
        try (var out = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            out.write("Sencentra conversation export (unencrypted)\nLocal: " + localId + "\nPeer: " + peer
                    + "\nExported: " + Instant.now() + "\n\n");
            storage.visitExportRows(localId, peer, row -> {
                var entry = decode(row);
                out.write(Instant.ofEpochMilli(entry.createdAt()) + " "
                        + (localId.equals(entry.source()) ? "YOU" : "PEER") + " [" + safe(entry.status()) + "] "
                        + safe(entry.id()) + "\n");
                if (entry.forwarded())
                    out.write("  Forwarded\n");
                if (entry.replyTo() != null)
                    out.write("  Reply to: " + safe(entry.replyTo()) + "\n");
                if (entry.revision() > 0)
                    out.write("  Edited: v" + entry.revision() + "\n");
                if (entry.attachment() != null)
                    out.write("  File: " + safe(entry.attachment().fileName()) + " (" + entry.attachment().size()
                            + " bytes, " + safe(entry.attachment().mediaType()) + ")\n");
                out.write("  " + safe(entry.text()).replace("\n", "\n  ") + "\n\n");
                count[0]++;
            });
            out.write("Messages: " + count[0] + "\n");
        }
        return count[0];
    }

    private static String safe(String value) {
        return value.replace("\r\n", "\n").replace('\r', '\n').replaceAll("[\\p{Cc}&&[^\\n\\t]]", "�");
    }
}
