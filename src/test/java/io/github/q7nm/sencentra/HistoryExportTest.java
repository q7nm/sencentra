package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.files.model.FileWorkProgress;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.messaging.HistoryExport;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.protocol.JsonDecoding;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;

@Tag("component")
@Tag("history-export")
@Timeout(180)
final class HistoryExportTest {

    private static final String LOCAL = "a".repeat(64), PEER = "b".repeat(64), OTHER = "c".repeat(64);

    private static void rejected(@NonNull Executable action) {
        var failure = assertThrows(Exception.class, action);
        assertTrue(failure instanceof IOException || failure instanceof GeneralSecurityException
                || failure instanceof IllegalArgumentException, () -> "Unexpected rejection: " + failure);
    }

    @Test
    void exportsSelectedHistoryWithoutChangingMessages(@TempDir Path root) throws Exception {
        char[] password = "export-password".toCharArray();
        try (var vault = new VaultManager(root.resolve("vault.bin"))) {
            vault.create(password);
            var database = new DatabaseManager(root.resolve("sencentra.db"));
            database.initialize();
            var storage = new MessageStorage(database);
            try (var crypto = new HistoryEncryptionService(vault.deriveKey("history"));
                    var spool = FileSpool.open(database, LOCAL, vault)) {
                String original = UUID.randomUUID().toString(), reply = UUID.randomUUID().toString();
                store(storage, crypto, original, PEER, LOCAL, new MessageContent("Привет!\nsecond line", null), 1,
                        "RECEIVED", true, false);
                store(storage, crypto, reply, LOCAL, PEER, new MessageContent("old revision", original), 2, "DELIVERED",
                        false, false);
                store(storage, crypto, UUID.randomUUID().toString(), LOCAL, OTHER,
                        new MessageContent("foreign-secret", null), 3, "DELIVERED", false, false);
                store(storage, crypto, UUID.randomUUID().toString(), PEER, LOCAL,
                        MessageContent.edit(reply, 1, "control-secret"), 4, "RECEIVED", false, true);
                storage.saveMessage(new Message(UUID.randomUUID().toString(), PEER, LOCAL, new byte[0], null, 5,
                        "DELETED", false, false));
                String edited = "новый текст \"quoted\"";
                edit(database, crypto, reply, LOCAL, PEER, 2, edited);
                var manifest = spool.prepareOutgoing(new byte[] { 1, 2, 3 }, "Holiday.JPG", PEER, "image/jpeg",
                        FileWorkProgress.NONE);
                String transfer = manifest.transferId();
                try (var c = database.getConnection();
                        var p = c.prepareStatement(
                                """
                                        INSERT INTO messages(message_id,source_id,destination_id,encrypted_payload,created_at,status,control,file_offer_record,attachment_metadata)
                                        VALUES (?,?,?,X'',6,'DELIVERED',1,1,?)
                                        """)) {
                    p.setString(1, transfer);
                    p.setString(2, LOCAL);
                    p.setString(3, PEER);
                    p.setBytes(4, crypto.encrypt(new FileAttachmentMetadata(manifest, "old caption", original).encode(),
                            transfer, LOCAL, PEER));
                    p.executeUpdate();
                }
                edit(database, crypto, transfer, LOCAL, PEER, 1, "new caption");
                var export = new HistoryExport(LOCAL, storage, crypto);
                Path json = root.resolve("chat.json"), txt = root.resolve("chat.txt");
                rejected(() -> export.export(PEER, json, HistoryExport.Format.JSON, false));
                assertTrue(!Files.exists(json), "Unconfirmed export created file");
                assertTrue(export.export(PEER, json, HistoryExport.Format.JSON, true).messages() == 3, "JSON count");
                assertTrue(export.export(PEER, txt, HistoryExport.Format.TXT, true).messages() == 3, "TXT count");
                String raw = Files.readString(json), plain = Files.readString(txt);
                var parsed = JsonDecoding.createMapper().readTree(raw);
                var messages = parsed.get("messages");
                assertTrue(parsed.get("messageCount").asInt() == 3 && messages.size() == 3, "JSON geometry");
                assertTrue(messages.get(0).get("messageId").asString().equals(original), "Chronology");
                assertTrue(messages.get(0).get("text").asString().equals("Привет!\nsecond line"), "Text changed");
                assertTrue(messages.get(1).get("text").asString().equals(edited)
                        && messages.get(1).get("replyToMessageId").asString().equals(original)
                        && messages.get(1).get("revision").asInt() == 2, "Edited reply lost");
                assertTrue(messages.get(2).get("attachment").get("fileName").asString().equals("Holiday.JPG")
                        && messages.get(2).get("text").asString().equals("new caption"), "Attachment lost");
                for (String forbidden : new String[] { "old revision", "old caption", "foreign-secret",
                        "control-secret", "sealed_metadata", "encrypted_payload" })
                    assertTrue(!raw.contains(forbidden) && !plain.contains(forbidden),
                            "Unexpected content: " + forbidden);
                assertTrue(plain.contains("Привет!") && plain.contains(edited) && plain.contains("Holiday.JPG"),
                        "TXT content");
                assertTrue(storage.findMessageById(original).orElseThrow().unread(), "Export marked message read");
                rejected(() -> export.export(PEER, json, HistoryExport.Format.JSON, true));
                assertTrue(Files.readString(json).equals(raw), "Export overwritten");
                if (Files.getFileStore(root).supportsFileAttributeView("posix"))
                    assertTrue(Files.getPosixFilePermissions(json).equals(PosixFilePermissions.fromString("rw-------")),
                            "Insecure file mode");
                try (var c = database.getConnection();
                        var p = c.prepareStatement("UPDATE message_edits SET local_payload=X'01' WHERE message_id=?")) {
                    p.setString(1, reply);
                    p.executeUpdate();
                }
                Path failed = root.resolve("failed.json");
                rejected(() -> export.export(PEER, failed, HistoryExport.Format.JSON, true));
                assertTrue(!Files.exists(failed), "Partial export published");
                try (var files = Files.list(root)) {
                    assertTrue(files.noneMatch(p -> p.getFileName().toString().startsWith(".sencentra-export-")),
                            "Temporary plaintext leaked");
                }
            }
        } finally {
            Arrays.fill(password, '\0');
            try (var files = Files.walk(root)) {
                for (Path p : files.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }

    private static void store(MessageStorage storage, HistoryEncryptionService crypto, String id, String from,
            String to, MessageContent content, long time, String status, boolean unread, boolean control)
            throws Exception {
        storage.saveMessage(new Message(id, from, to, "RECEIVED".equals(status) ? new byte[] { 1 } : new byte[0],
                crypto.encrypt(content.encode(), id, from, to), time, status, unread, control));
    }

    private static void edit(DatabaseManager database, HistoryEncryptionService crypto, String id, String from,
            String to, long revision, String text) throws Exception {
        try (var c = database.getConnection(); var p = c.prepareStatement("INSERT INTO message_edits VALUES(?,?,?)")) {
            p.setString(1, id);
            p.setLong(2, revision);
            p.setBytes(3, crypto.encrypt(MessageContent.edit(id, revision, text).encode(), id, from, to));
            p.executeUpdate();
        }
    }
}
