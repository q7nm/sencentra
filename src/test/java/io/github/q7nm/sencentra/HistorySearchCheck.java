package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.messaging.HistorySearch;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;
import io.github.q7nm.sencentra.messaging.model.Message;
import io.github.q7nm.sencentra.messaging.model.MessageContent;
import io.github.q7nm.sencentra.security.vault.HistoryEncryptionService;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.messaging.MessageStorage;
import io.github.q7nm.sencentra.files.storage.FileSpool;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Objects;
import java.util.Locale;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public final class HistorySearchCheck {
        private static final String LOCAL = "a".repeat(64), PEER = "b".repeat(64), OTHER = "c".repeat(64);

        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        public static void main(String[] args) throws Exception {
                Path root = Files.createTempDirectory("sencentra-history-search-");
                char[] password = "history-search-password".toCharArray();
                try (var vault = new VaultManager(root.resolve("vault.bin"))) {
                        vault.create(password);
                        var db = new DatabaseManager(root.resolve("sencentra.db"));
                        db.initialize();
                        var storage = new MessageStorage(db);
                        try (var crypto = new HistoryEncryptionService(vault.deriveKey("history"));
                                        var spool = FileSpool.open(db, LOCAL, vault)) {
                                String original = insert(storage, crypto, LOCAL, PEER, "old hidden phrase", 10,
                                                "DELIVERED", false, false);
                                String incoming = insert(storage, crypto, PEER, LOCAL, "ПРИВЕТ мир", 11, "RECEIVED",
                                                true, false);
                                String other = insert(storage, crypto, OTHER, LOCAL, "привет другой", 11, "RECEIVED",
                                                true, false);
                                insert(storage, crypto, PEER, LOCAL, "привет deleted", 12, "DELETED", false, false);
                                insert(storage, crypto, PEER, OTHER, "привет foreign", 13, "RECEIVED", false, false);
                                insert(storage, crypto, PEER, LOCAL, "привет internal", 14, "RECEIVED", false, true);
                                byte[] edit = crypto.encrypt(MessageContent.edit(original, 2, "новый привет").encode(),
                                                original, LOCAL, PEER);
                                try (var c = db.getConnection();
                                                var p = c.prepareStatement("INSERT INTO message_edits VALUES(?,?,?)")) {
                                        p.setString(1, original);
                                        p.setLong(2, 2);
                                        p.setBytes(3, edit);
                                        p.executeUpdate();
                                }
                                var editable = storage.findLatestEditableMessage(LOCAL, PEER).orElseThrow();
                                check(editable.message().messageId().equals(original)
                                                && editable.edit().orElseThrow().revision() == 2,
                                                "Latest own message includes current revision");
                                check(storage.findLatestEditableMessage(LOCAL, OTHER).isEmpty(),
                                                "Incoming-only conversation has no edit target");
                                var manifest = spool.prepareOutgoing(new byte[] { 1, 2, 3 }, "Holiday.JPG", PEER,
                                                "image/jpeg");
                                String transfer = manifest.transferId();
                                byte[] metadata = crypto.encrypt(
                                                new FileAttachmentMetadata(manifest, "old caption", null).encode(),
                                                transfer, LOCAL, PEER);
                                try (var c = db.getConnection();
                                                var p = c.prepareStatement(
                                                                """
                                                                                INSERT INTO messages(message_id,source_id,destination_id,encrypted_payload,created_at,status,control,file_offer_record,attachment_metadata)
                                                                                VALUES (?,?,?,X'',15,'DELIVERED',1,1,?)
                                                                                """)) {
                                        p.setString(1, transfer);
                                        p.setString(2, LOCAL);
                                        p.setString(3, PEER);
                                        p.setBytes(4, metadata);
                                        p.executeUpdate();
                                }
                                byte[] caption = crypto.encrypt(
                                                MessageContent.edit(transfer, 1, "new caption").encode(), transfer,
                                                LOCAL, PEER);
                                try (var c = db.getConnection();
                                                var p = c.prepareStatement("INSERT INTO message_edits VALUES(?,?,?)")) {
                                        p.setString(1, transfer);
                                        p.setLong(2, 1);
                                        p.setBytes(3, caption);
                                        p.executeUpdate();
                                }
                                var latestEditable = storage.findLatestEditableMessage(LOCAL, PEER).orElseThrow();
                                check(latestEditable.message().messageId().equals(transfer)
                                                && latestEditable.attachment().isPresent()
                                                && latestEditable.edit().orElseThrow().revision() == 1,
                                                "Latest own attachment caption");
                                var joined = storage.findHistoryRows(LOCAL, PEER, 10, 0);
                                check(joined.size() == 3 && joined.getFirst().message().messageId().equals(transfer)
                                                && joined.getLast().message().messageId().equals(original),
                                                "Joined history visibility/order");
                                check(Arrays.equals(joined.getFirst().attachment().orElseThrow().metadata(), metadata)
                                                && Arrays.equals(joined.getFirst().edit().orElseThrow().localPayload(),
                                                                caption)
                                                && joined.getFirst().edit().orElseThrow().revision() == 1,
                                                "Joined attachment and caption edit");
                                check(joined.get(1).edit().isEmpty() && joined.get(1).attachment().isEmpty()
                                                && joined.get(1).message().unread(),
                                                "Joined unedited incoming message");
                                check(joined.getLast().edit().orElseThrow().revision() == 2
                                                && Arrays.equals(joined.getLast().edit().orElseThrow().localPayload(),
                                                                edit),
                                                "Joined text edit");
                                check(storage.findHistoryRows(LOCAL, PEER, 1, 1).getFirst().message().messageId()
                                                .equals(incoming),
                                                "Joined history offset");
                                var latest = storage.findConversations(LOCAL, 10, 0).getFirst().lastHistory();
                                check(latest.message().messageId().equals(transfer) && latest.attachment().isPresent()
                                                && latest.edit().orElseThrow().revision() == 1,
                                                "Joined conversation latest attachment");
                                check(storage.historyOffset(LOCAL, PEER, transfer).orElseThrow() == 0,
                                                "attachment history offset");
                                check(storage.historyOffset(LOCAL, PEER, incoming).orElseThrow() == 1,
                                                "incoming history offset");
                                check(storage.historyOffset(LOCAL, PEER, original).orElseThrow() == 2,
                                                "edited history offset");
                                check(storage.historyOffset(LOCAL, PEER, other).isEmpty(),
                                                "foreign conversation history offset");
                                checkConversationSearch(db, storage);
                                var search = new HistorySearch(LOCAL, storage, crypto);
                                var page = search.search(null, "привет", 10, null);
                                check(page.hits().size() == 3 && page.hits().stream()
                                                .map(nonnullValue -> Objects.requireNonNull(nonnullValue).messageId())
                                                .collect(Collectors.toSet()).equals(Set.of(original, incoming, other)),
                                                "Global case-insensitive search");
                                check(search.search(PEER, "привет", 10, null).hits().size() == 2, "Peer filter");
                                check(search.search(null, "old hidden", 10, null).hits().isEmpty(),
                                                "Old revision exposed");
                                check(search.search(null, "old caption", 10, null).hits().isEmpty(),
                                                "Old caption exposed");
                                check(search.search(null, "new caption", 10, null).hits().getFirst().revision() == 1,
                                                "Latest caption missing");
                                check(search.search(null, "holiday.jpg", 10, null).hits().getFirst().messageId()
                                                .equals(transfer), "Filename search");
                                var ids = new HashSet<String>();
                                HistorySearchPage.Cursor cursor = null;
                                do {
                                        var p = search.search(null, "привет", 1, cursor);
                                        for (var hit : p.hits())
                                                check(ids.add(hit.messageId()), "Duplicate page result");
                                        cursor = p.next();
                                } while (cursor != null);
                                check(ids.size() == 3, "Lost tied timestamp result");
                                ids.clear();
                                cursor = null;
                                do {
                                        var p = search.search(PEER, "привет", 1, cursor);
                                        for (var hit : p.hits())
                                                check(ids.add(hit.messageId()), "Duplicate peer page result");
                                        cursor = p.next();
                                } while (cursor != null);
                                check(ids.equals(Set.of(original, incoming)), "Peer paging lost or included messages");
                                for (int i = 0; i < 130; i++)
                                        insert(storage, crypto, LOCAL, PEER, "unrelated", 100 + i, "DELIVERED", false,
                                                        false);
                                check(storage.historyOffset(LOCAL, PEER, incoming).orElseThrow() == 131,
                                                "older page offset");
                                var limited = search.search(null, "привет", 10, null);
                                check(limited.hits().isEmpty() && limited.scanned() == 128 && limited.next() != null,
                                                "Scan budget");
                                check(search.search(null, "привет", 10, limited.next()).hits().size() == 3,
                                                "Continue empty page");
                                check(storage.findMessageById(incoming).orElseThrow().unread(),
                                                "Search marked message read");
                                for (int i = 0; i < 420; i++)
                                        insert(storage, crypto, LOCAL, PEER, "prefix", 1000 + i, "DELIVERED", false,
                                                        false);
                                var prefix = storage.findMessagesWithPeerPrefix(LOCAL, PEER, 501);
                                var expanded = storage.findMessagesWithPeerPrefix(LOCAL, PEER, 601);
                                check(prefix.size() == 501 && expanded.size() == 553,
                                                "Prefix crosses former 500 row cap");
                                check(prefix.stream().map(item -> Objects.requireNonNull(item).messageId()).toList()
                                                .equals(
                                                                expanded.subList(0, 501).stream()
                                                                                .map(item -> Objects
                                                                                                .requireNonNull(item)
                                                                                                .messageId())
                                                                                .toList()),
                                                "Prefix stable newest ordering");
                                check(expanded.getLast().messageId().equals(original), "Oldest message preserved");
                                check(expanded.stream().map(item -> Objects.requireNonNull(item).messageId()).distinct()
                                                .count() == 553, "Duplicate prefix messages");
                                String newest = insert(storage, crypto, PEER, LOCAL, "new arrival", 2000, "RECEIVED",
                                                true, false);
                                var refreshed = storage.findMessagesWithPeerPrefix(LOCAL, PEER, 554);
                                check(refreshed.getFirst().messageId().equals(newest)
                                                && refreshed.getLast().messageId().equals(original),
                                                "Expanded prefix preserves old anchor after new arrival");
                                var window = storage.findHistoryWindow(LOCAL, PEER, 100, null, null, 0);
                                check(window.rows().size() == 100 && window.older() && !window.newer()
                                                && window.anchorFound(),
                                                "Bounded latest window");
                                check(window.rows().getFirst().message().messageId().equals(newest),
                                                "Latest window begins at newest");
                                String firstAnchor = window.rows().getLast().message().messageId();
                                var olderWindow = storage.findHistoryWindow(LOCAL, PEER, 100, firstAnchor, null, 50);
                                check(olderWindow.rows().size() == 100 && olderWindow.newer() && olderWindow.older(),
                                                "Bounded older window");
                                check(olderWindow.rows().get(50).message().messageId().equals(firstAnchor),
                                                "Older window overlaps previous window");
                                String newerAnchor = olderWindow.rows().getFirst().message().messageId();
                                var backWindow = storage.findHistoryWindow(LOCAL, PEER, 100, newerAnchor, null, 50);
                                check(backWindow.rows().stream().map(row -> row.message().messageId()).toList()
                                                .equals(window.rows().stream().map(row -> row.message().messageId())
                                                                .toList())
                                                && !backWindow.newer(), "Return to latest window");
                                var distant = storage.findHistoryWindow(LOCAL, PEER, 100, original, null, 50);
                                check(distant.rows().size() == 51 && distant.newer() && !distant.older()
                                                && distant.anchorFound()
                                                && distant.rows().getLast().message().messageId().equals(original),
                                                "Distant anchor bounded jump");
                                String stableAnchor = distant.rows().getFirst().message().messageId();
                                var stable = storage.findHistoryWindow(LOCAL, PEER, 100, stableAnchor, null, 0);
                                String tied = insert(storage, crypto, LOCAL, PEER, "same timestamp", 2000, "DELIVERED",
                                                false, false);
                                var afterArrival = storage.findHistoryWindow(LOCAL, PEER, 100, stableAnchor, null, 0);
                                check(afterArrival.rows().stream().map(row -> row.message().messageId()).toList()
                                                .equals(stable.rows().stream().map(row -> row.message().messageId())
                                                                .toList()),
                                                "Anchored window survives a new arrival");
                                check(storage.findHistoryWindow(LOCAL, PEER, 100, null, null, 0).rows().getFirst()
                                                .message().messageId().equals(tied),
                                                "Window preserves rowid ordering for equal timestamps");
                                var missing = storage.findHistoryWindow(LOCAL, PEER, 100, other, stableAnchor, 0);
                                check(!missing.anchorFound()
                                                && missing.rows().getFirst().message().messageId().equals(stableAnchor),
                                                "Foreign anchor rejected; valid fallback retained");
                                var references = storage.findHistoryReferences(LOCAL, PEER,
                                                Set.of(original, transfer, other));
                                check(references.size() == 2
                                                && references.stream().allMatch(row -> row.edit().isPresent()),
                                                "Bounded references include current edits, exclude other chats");
                                check(storage.findMessageById(incoming).orElseThrow().unread(),
                                                "Window and references did not mark read");
                                try {
                                        storage.findHistoryWindow(LOCAL, PEER, 500, null, null, 0);
                                        throw new AssertionError("Oversized history window");
                                } catch (IllegalArgumentException expected) {
                                }
                                try {
                                        storage.findHistoryWindow(LOCAL, PEER, 100, null, null, 100);
                                        throw new AssertionError("Invalid history window center");
                                } catch (IllegalArgumentException expected) {
                                }
                                try {
                                        storage.findMessagesWithPeer(LOCAL, PEER, 501, 0);
                                        throw new AssertionError("Paged API lost limit");
                                } catch (IllegalArgumentException expected) {
                                }
                                try {
                                        storage.findMessagesWithPeerPrefix(LOCAL, PEER, 0);
                                        throw new AssertionError("Zero prefix accepted");
                                } catch (IllegalArgumentException expected) {
                                }
                                try {
                                        search.search(null, " ", 10, null);
                                        throw new AssertionError("Blank query accepted");
                                } catch (IllegalArgumentException expected) {
                                }
                                try {
                                        search.search(null, "x", 51, null);
                                        throw new AssertionError("Oversized result limit accepted");
                                } catch (IllegalArgumentException expected) {
                                }
                                checkConversationPrefix(storage, crypto);
                                String editPeer = "e".repeat(64);
                                insert(storage, crypto, LOCAL, editPeer, "first", 5000, "DELIVERED", false, false);
                                String lastOwn = insert(storage, crypto, LOCAL, editPeer, "second", 5000, "QUEUED",
                                                false, false);
                                insert(storage, crypto, editPeer, LOCAL, "incoming", 5001, "RECEIVED", true, false);
                                insert(storage, crypto, LOCAL, editPeer, "deleted", 5002, "DELETED", false, false);
                                insert(storage, crypto, LOCAL, editPeer, "control", 5003, "QUEUED", false, true);
                                check(storage.findLatestEditableMessage(LOCAL, editPeer).orElseThrow().message()
                                                .messageId().equals(lastOwn),
                                                "Latest own edit target skips incoming, deleted, control and other conversations");
                        }
                        System.out.println(
                                        "Sencentra bounded encrypted history search, latest edits and pagination checks passed");
                } finally {
                        Arrays.fill(password, '\0');
                        try (var paths = Files.walk(root)) {
                                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(p);
                        }
                }
        }

        private static void checkConversationSearch(DatabaseManager db, MessageStorage storage) throws Exception {
                String contactOnly = "d".repeat(64);
                try (var connection = db.getConnection();
                                var peer = connection.prepareStatement(
                                                "INSERT INTO peers(node_id,public_key,display_name,first_seen,last_seen) VALUES(?,X'01',?,0,0)");
                                var contact = connection.prepareStatement(
                                                "INSERT INTO contacts(node_id,nickname,created_at) VALUES(?,?,0)");
                                var state = connection.prepareStatement(
                                                "INSERT INTO settings(setting_key,setting_value) VALUES(?,?)")) {
                        peer.setString(1, PEER);
                        peer.setString(2, "Владислав");
                        peer.executeUpdate();
                        peer.setString(1, OTHER);
                        peer.setString(2, "ВЛАДимир");
                        peer.executeUpdate();
                        contact.setString(1, PEER);
                        contact.setString(2, "Друг_100%");
                        contact.executeUpdate();
                        contact.setString(1, contactOnly);
                        contact.setString(2, "Влад без чата");
                        contact.executeUpdate();
                        state.setString(1, "conversation_state_" + OTHER);
                        state.setString(2, "ARCHIVED");
                        state.executeUpdate();
                }
                try {
                        var matches = storage.searchConversations(LOCAL, "вЛаД", 10, 0);
                        check(matches.size() == 2 && matches.stream()
                                        .anyMatch(row -> row.peerId().equals(OTHER) && row.archived()),
                                        "Unicode chat search includes archived non-contacts");
                        check(matches.stream().noneMatch(row -> row.peerId().equals(contactOnly)),
                                        "Contact without chat excluded");
                        check(storage.searchConversations(LOCAL, "дРУГ_100%", 10, 0).getFirst().peerId().equals(PEER),
                                        "Literal nickname search");
                        check(storage.searchConversations(LOCAL, "100_", 10, 0).isEmpty(), "No SQL wildcard matching");
                        check(storage.searchConversations(LOCAL, "влад", 1, 1).getFirst().peerId()
                                        .equals(matches.get(1).peerId()),
                                        "Stable chat search pagination");
                        check(storage.findConversations(LOCAL, 10, 0, false).size() == 1
                                        && storage.findConversations(LOCAL, 10, 0, true).size() == 1,
                                        "Normal and archive listings unchanged");
                } finally {
                        try (var connection = db.getConnection();
                                        var delete = connection
                                                        .prepareStatement("DELETE FROM settings WHERE setting_key=?")) {
                                delete.setString(1, "conversation_state_" + OTHER);
                                delete.executeUpdate();
                        }
                }
        }

        private static void checkConversationPrefix(MessageStorage storage, HistoryEncryptionService crypto)
                        throws Exception {
                for (int i = 1; i <= 510; i++) {
                        String peer = String.format(Locale.ROOT, "%064x", i);
                        insert(storage, crypto, LOCAL, peer, "conversation prefix", 3000 + i, "DELIVERED", false,
                                        false);
                }
                var first = storage.findConversationsPrefix(LOCAL, 50, false);
                var all = storage.findConversationsPrefix(LOCAL, 601, false);
                check(all.size() == 512, "Conversation prefix truncated");
                check(all.stream().map(row -> Objects.requireNonNull(row).peerId()).distinct().count() == 512,
                                "Duplicate conversation prefix");
                check(first.stream().map(row -> Objects.requireNonNull(row).peerId()).toList().equals(
                                all.subList(0, 50).stream().map(row -> Objects.requireNonNull(row).peerId()).toList()),
                                "Conversation prefix ordering");
                try {
                        storage.findConversations(LOCAL, 501, 0);
                        throw new AssertionError("Paged API lost limit");
                } catch (IllegalArgumentException expected) {
                }
                String pinned = String.format(Locale.ROOT, "%064x", 1);
                String draft = String.format(Locale.ROOT, "%064x", 2);
                String archived = String.format(Locale.ROOT, "%064x", 3);
                storage.setConversationState(LOCAL, pinned, MessageStorage.ConversationState.PINNED);
                storage.setConversationState(LOCAL, archived, MessageStorage.ConversationState.ARCHIVED);
                var prioritized = storage.findConversationsPrefix(LOCAL, 2, false, Set.of(draft, archived));
                check(prioritized.size() == 2 && prioritized.get(0).peerId().equals(pinned)
                                && prioritized.get(1).peerId().equals(draft),
                                "Pinned and draft priority before prefix limit");
                check(storage.findConversationsPrefix(LOCAL, 2, true, Set.of(draft, archived)).stream()
                                .map(row -> Objects.requireNonNull(row).peerId()).toList().equals(List.of(archived)),
                                "Draft priority must preserve archive scope");
                check(storage.findConversationsPrefix(LOCAL, 2, false).get(1).peerId()
                                .equals(first.getFirst().peerId()),
                                "Normal conversation order unchanged");
        }

        private static String insert(MessageStorage storage, HistoryEncryptionService crypto,
                        String from, String to, String text, long time, String status,
                        boolean unread, boolean control) throws Exception {
                String id = UUID.randomUUID().toString();
                if ("DELETED".equals(status)) {
                        storage.saveMessage(new Message(id, from, to, new byte[0], null, time, status, false, control));
                } else {
                        byte[] plain = control ? MessageContent.edit(UUID.randomUUID().toString(), 1, text).encode()
                                        : new MessageContent(text, null).encode();
                        byte[] sealed = crypto.encrypt(plain, id, from, to);
                        byte[] wire = "RECEIVED".equals(status) ? new byte[] { 1, 2, 3 } : new byte[0];
                        storage.saveMessage(new Message(id, from, to, wire, sealed, time, status, unread, control));
                }
                return id;
        }
}
