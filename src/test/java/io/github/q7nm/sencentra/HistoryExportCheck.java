package io.github.q7nm.sencentra;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;

import io.github.q7nm.sencentra.messaging.HistoryExport;
import io.github.q7nm.sencentra.messaging.model.*;
import io.github.q7nm.sencentra.security.vault.*;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.util.*;

public final class HistoryExportCheck {
        private static final String LOCAL = "a".repeat(64), PEER = "b".repeat(64), OTHER = "c".repeat(64);

        private interface Checked {
                void run() throws Exception;
        }

        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        private static void rejected(Checked action) throws Exception {
                try {
                        action.run();
                        throw new AssertionError("Invalid export accepted");
                } catch (IOException | GeneralSecurityException | IllegalArgumentException expected) {
                }
        }

        public static void main(String[] args) throws Exception {
                Path root = Files.createTempDirectory("sencentra-history-export-");
                char[] password = "export-password".toCharArray();
                try (var vault = new VaultManager(root.resolve("vault.bin"))) {
                        vault.create(password);
                        var database = new DatabaseManager(root.resolve("sencentra.db"));
                        database.initialize();
                        var storage = new MessageStorage(database);
                        try (var crypto = new HistoryEncryptionService(vault.deriveKey("history"));
                                        var spool = FileSpool.open(database, LOCAL, vault)) {
                                String original = UUID.randomUUID().toString(), reply = UUID.randomUUID().toString();
                                store(storage, crypto, original, PEER, LOCAL,
                                                new MessageContent("Привет!\nsecond line", null), 1,
                                                "RECEIVED", true, false);
                                store(storage, crypto, reply, LOCAL, PEER, new MessageContent("old revision", original),
                                                2, "DELIVERED",
                                                false, false);
                                store(storage, crypto, UUID.randomUUID().toString(), LOCAL, OTHER,
                                                new MessageContent("foreign-secret", null), 3, "DELIVERED", false,
                                                false);
                                store(storage, crypto, UUID.randomUUID().toString(), PEER, LOCAL,
                                                MessageContent.edit(reply, 1, "control-secret"), 4, "RECEIVED", false,
                                                true);
                                storage.saveMessage(new Message(UUID.randomUUID().toString(), PEER, LOCAL, new byte[0],
                                                null, 5,
                                                "DELETED", false, false));
                                String edited = "новый текст \"quoted\"";
                                edit(database, crypto, reply, LOCAL, PEER, 2, edited);
                                var manifest = spool.prepareOutgoing(new byte[] { 1, 2, 3 }, "Holiday.JPG", PEER,
                                                "image/jpeg");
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
                                        p.setBytes(4, crypto.encrypt(
                                                        new FileAttachmentMetadata(manifest, "old caption", original)
                                                                        .encode(),
                                                        transfer, LOCAL, PEER));
                                        p.executeUpdate();
                                }
                                edit(database, crypto, transfer, LOCAL, PEER, 1, "new caption");
                                var export = new HistoryExport(LOCAL, storage, crypto);
                                Path json = root.resolve("chat.json"), txt = root.resolve("chat.txt");
                                rejected(() -> export.export(PEER, json, HistoryExport.Format.JSON, false));
                                check(!Files.exists(json), "Unconfirmed export created file");
                                check(export.export(PEER, json, HistoryExport.Format.JSON, true).messages() == 3,
                                                "JSON count");
                                check(export.export(PEER, txt, HistoryExport.Format.TXT, true).messages() == 3,
                                                "TXT count");
                                String raw = Files.readString(json), plain = Files.readString(txt);
                                var parsed = new ObjectMapper().readTree(raw);
                                var messages = parsed.get("messages");
                                check(parsed.get("messageCount").asInt() == 3 && messages.size() == 3, "JSON geometry");
                                check(messages.get(0).get("messageId").asText().equals(original), "Chronology");
                                check(messages.get(0).get("text").asText().equals("Привет!\nsecond line"),
                                                "Text changed");
                                check(messages.get(1).get("text").asText().equals(edited)
                                                && messages.get(1).get("replyToMessageId").asText().equals(original)
                                                && messages.get(1).get("revision").asInt() == 2, "Edited reply lost");
                                check(messages.get(2).get("attachment").get("fileName").asText().equals("Holiday.JPG")
                                                && messages.get(2).get("text").asText().equals("new caption"),
                                                "Attachment lost");
                                for (String forbidden : new String[] { "old revision", "old caption", "foreign-secret",
                                                "control-secret", "sealed_metadata", "encrypted_payload" })
                                        check(!raw.contains(forbidden) && !plain.contains(forbidden),
                                                        "Unexpected content: " + forbidden);
                                check(plain.contains("Привет!") && plain.contains(edited)
                                                && plain.contains("Holiday.JPG"),
                                                "TXT content");
                                check(storage.findMessageById(original).orElseThrow().unread(),
                                                "Export marked message read");
                                rejected(() -> export.export(PEER, json, HistoryExport.Format.JSON, true));
                                check(Files.readString(json).equals(raw), "Export overwritten");
                                if (Files.getFileStore(root).supportsFileAttributeView("posix"))
                                        check(Files.getPosixFilePermissions(json)
                                                        .equals(PosixFilePermissions.fromString("rw-------")),
                                                        "Insecure file mode");
                                try (var c = database.getConnection();
                                                var p = c.prepareStatement(
                                                                "UPDATE message_edits SET local_payload=X'01' WHERE message_id=?")) {
                                        p.setString(1, reply);
                                        p.executeUpdate();
                                }
                                Path failed = root.resolve("failed.json");
                                rejected(() -> export.export(PEER, failed, HistoryExport.Format.JSON, true));
                                check(!Files.exists(failed), "Partial export published");
                                try (var files = Files.list(root)) {
                                        check(files.noneMatch(p -> p.getFileName().toString()
                                                        .startsWith(".sencentra-export-")),
                                                        "Temporary plaintext leaked");
                                }
                        }
                        System.out.println(
                                        "Sencentra plaintext conversation export, current revisions and safe publication checks passed");
                } finally {
                        Arrays.fill(password, '\0');
                        try (var files = Files.walk(root)) {
                                for (Path p : files.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(p);
                        }
                }
        }

        private static void store(MessageStorage storage, HistoryEncryptionService crypto, String id, String from,
                        String to,
                        MessageContent content, long time, String status, boolean unread, boolean control)
                        throws Exception {
                storage.saveMessage(new Message(id, from, to,
                                "RECEIVED".equals(status) ? new byte[] { 1 } : new byte[0],
                                crypto.encrypt(content.encode(), id, from, to), time, status, unread, control));
        }

        private static void edit(DatabaseManager database, HistoryEncryptionService crypto, String id, String from,
                        String to,
                        long revision, String text) throws Exception {
                try (var c = database.getConnection();
                                var p = c.prepareStatement("INSERT INTO message_edits VALUES(?,?,?)")) {
                        p.setString(1, id);
                        p.setLong(2, revision);
                        p.setBytes(3, crypto.encrypt(MessageContent.edit(id, revision, text).encode(), id, from, to));
                        p.executeUpdate();
                }
        }
}
