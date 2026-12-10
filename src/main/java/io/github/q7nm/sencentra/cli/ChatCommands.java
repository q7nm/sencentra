package io.github.q7nm.sencentra.cli;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.BufferedReader;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.messaging.HistoryExport;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.messaging.model.HistorySearchPage;
import io.github.q7nm.sencentra.storage.messaging.MessageRows;

final class ChatCommands {

    private final NodeRuntime runtime;
    private final BufferedReader input;
    private String historySearchPeer, historySearchQuery;
    private HistorySearchPage.Cursor historySearchCursor;

    ChatCommands(NodeRuntime runtime, BufferedReader input) {
        this.runtime = runtime;
        this.input = input;
    }

    void establishSession(String[] parts) throws Exception {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: session <nodeId>");
        }

        System.out.println(ConsoleColors
                .blue(tr("Trying a direct connection, selecting the best route and establishing a secure session...")));
        runtime.getContactService().resolveContact(parts[1]).get(30, TimeUnit.SECONDS);
        System.out.println(ConsoleColors.green(tr("Route ready. Secure session established.")));
    }

    void copyMessage(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: " + parts[0] + " <peerId> <messageId> [destinationId]");
        String[] target = parts[2].split("\\s+");
        boolean forward = parts[0].equals("forward") || parts[0].equals("file-forward");
        if (target.length != (forward ? 2 : 1))
            throw new IllegalArgumentException("Invalid copy command");
        String id = switch (parts[0]) {
            case "retry" -> runtime.getChatService().retryText(parts[1], target[0]).toCompletableFuture().get();
            case "forward" ->
                runtime.getChatService().forwardText(parts[1], target[0], target[1]).toCompletableFuture().get();
            case "file-retry" ->
                runtime.getFileOperations().retry(parts[1], target[0]).completion().toCompletableFuture().get();
            case "file-forward" -> runtime.getFileOperations().forward(parts[1], target[0], target[1]).completion()
                    .toCompletableFuture().get();
            default -> throw new IllegalArgumentException("Invalid copy command");
        };
        System.out.println(tr("Copy/retry queued: ") + id);
    }

    void sendMessage(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: send <nodeId> <message>");
        }

        String messageId = runtime.getChatService().sendMessage(parts[1], parts[2]).get(30, TimeUnit.SECONDS);

        System.out.println(ConsoleColors.green(tr("Message saved to outbox.")) + tr(" Waiting for delivery. ID: ")
                + ConsoleColors.gray(messageId));
    }

    void replyMessage(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: reply <nodeId> <messageId> <text>");
        }
        String[] reply = parts[2].split("\\s+", 2);
        if (reply.length != 2 || reply[1].isBlank()) {
            throw new IllegalArgumentException("Usage: reply <nodeId> <messageId> <text>");
        }
        String messageId = runtime.getChatService().sendMessage(parts[1], reply[1], reply[0]).get(30, TimeUnit.SECONDS);
        System.out.println(ConsoleColors.green(tr("Reply saved to outbox.")) + tr(" ID: ") + ConsoleColors.gray(messageId));
    }

    void editMessage(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: edit <nodeId> <messageId> <text>");
        String[] edit = parts[2].split("\\s+", 2);
        if (edit.length != 2 || edit[1].isBlank()) {
            throw new IllegalArgumentException("Usage: edit <nodeId> <messageId> <text>");
        }
        long revision = runtime.getChatService().editMessage(parts[1], edit[0], edit[1]).get(30, TimeUnit.SECONDS);
        System.out.println(ConsoleColors.green(tr("Edit queued.")) + tr(" Revision: ") + revision);
    }

    void deleteMessage(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: delete <nodeId> <messageId> [local|both]");
        }
        String[] deletion = parts[2].split("\\s+");
        if (deletion.length < 1 || deletion.length > 2
                || (deletion.length == 2 && !("local".equals(deletion[1]) || "both".equals(deletion[1])))) {
            throw new IllegalArgumentException("Usage: delete <nodeId> <messageId> [local|both]");
        }
        boolean both = deletion.length == 2 && "both".equals(deletion[1]);
        boolean changed = runtime.getChatService().deleteMessage(parts[1], deletion[0], both).get(30, TimeUnit.SECONDS);
        if (!changed)
            throw new IllegalArgumentException("Message not found or deletion is not permitted");
        System.out.println(ConsoleColors.green(both ? tr("Deleted locally; remote deletion queued.") : tr("Deleted locally.")));
    }

    void typing(String[] parts) throws Exception {
        if (parts.length != 3 || !("on".equals(parts[2]) || "off".equals(parts[2]))) {
            throw new IllegalArgumentException("Usage: typing <nodeId> <on|off>");
        }
        boolean sent = runtime.getChatService().setTyping(parts[1], "on".equals(parts[2])).get(5, TimeUnit.SECONDS);
        System.out.println(tr("Typing signal sent: ") + sent);
    }

    void typingStatus(String[] parts) {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: typing-status <nodeId>");
        System.out.println(tr("Typing: ") + parts[1] + " " + runtime.getChatService().getTypingPeers().contains(parts[1]));
    }

    void exportHistory(String line) throws Exception {
        String[] parts = line.trim().split("\\s+", 4);
        if (parts.length != 4)
            throw new IllegalArgumentException("Usage: history-export <nodeId> <txt|json> <path>");
        var format = HistoryExport.Format.valueOf(parts[2].toUpperCase(Locale.ROOT));
        System.out.println(
                tr("Warning: exported history will NOT be encrypted. Anyone with access to the file can read it."));
        System.out.print(tr("Type EXPORT to confirm: "));
        System.out.flush();
        var terminal = PasswordInput.terminal();
        String confirmation = terminal == null ? input.readLine() : terminal.readLine();
        if (!"EXPORT".equals(confirmation)) {
            System.out.println(tr("History export cancelled."));
            return;
        }
        var result = runtime.getChatService().exportHistory(parts[1], Path.of(parts[3]), format, true)
                .toCompletableFuture().get();
        System.out.println(tr("History exported: ") + result.path() + " (" + result.messages() + tr(" messages)"));
    }

    void searchHistory(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: history-search <nodeId|*> <query>");
        historySearchQuery = null;
        historySearchCursor = null;
        historySearchPeer = "*".equals(parts[1]) ? null : parts[1];
        historySearchQuery = parts[2];
        printSearchPage(null);
    }

    void nextHistorySearch(String[] parts) throws Exception {
        if (parts.length != 1)
            throw new IllegalArgumentException("Usage: history-search-next");
        if (historySearchQuery == null || historySearchCursor == null) {
            System.out.println(tr("No more history search pages."));
            return;
        }
        printSearchPage(historySearchCursor);
    }

    private void printSearchPage(HistorySearchPage.Cursor before) throws Exception {
        var page = runtime.getChatService().searchHistory(historySearchPeer, historySearchQuery, 20, before)
                .toCompletableFuture().get();
        historySearchCursor = page.next();
        System.out.println(tr("History search results: ") + page.hits().size() + tr(" (scanned ") + page.scanned() + ")");
        for (var hit : page.hits()) {
            String preview = hit.preview().replaceAll("\\p{Cntrl}", " ");
            String file = hit.fileName() == null ? "" : "[FILE " + hit.fileName().replaceAll("\\p{Cntrl}", " ") + "] ";
            System.out.println(Instant.ofEpochMilli(hit.createdAt()) + " " + (hit.outgoing() ? "YOU" : "PEER") + " "
                    + file + preview);
            System.out.println(tr("  Peer: ") + hit.peerId() + tr(" | ID: ") + hit.messageId()
                    + (hit.revision() > 0 ? tr(" | edited v") + hit.revision() : ""));
        }
        if (page.next() != null)
            System.out.println(tr("More history may match. Type history-search-next."));
        else {
            historySearchQuery = null;
            historySearchPeer = null;
            System.out.println(tr("End of history search."));
        }
    }

    void showHistory(String[] parts) throws Exception {
        if (parts.length < 2) {
            throw new IllegalArgumentException("Usage: history <nodeId> [limit] [offset]");
        }
        String[] page = parts.length == 3 ? parts[2].split("\\s+") : new String[0];
        if (page.length > 2) {
            throw new IllegalArgumentException("Usage: history <nodeId> [limit] [offset]");
        }
        int limit = page.length > 0 ? Integer.parseInt(page[0]) : 50;
        int offset = page.length > 1 ? Integer.parseInt(page[1]) : 0;

        List<ConversationMessage> messages = runtime.getChatService().getConversationHistory(parts[1], limit, offset);

        if (messages.isEmpty()) {
            System.out.println(ConsoleColors.gray(tr("No saved messages on this page.")));
            return;
        }

        System.out.println(ConsoleColors.bold(tr("Conversation history")));
        for (ConversationMessage message : messages) {
            String direction = message.outgoing() ? "YOU" : "PEER";
            String timestamp = Instant.ofEpochMilli(message.createdAt()).toString();

            System.out.println(
                    ConsoleColors.gray(timestamp) + " " + ConsoleColors.cyan(direction) + " " + historyText(message)
                            + (message.edited() ? " " + ConsoleColors.gray("(edited v" + message.revision() + ")") : "")
                            + " " + ConsoleColors.gray("[" + message.status() + "]"));
            System.out.println(ConsoleColors.gray(tr("  ID: ") + message.messageId()
                    + (message.replyToMessageId() == null ? "" : tr(" | Reply to: ") + message.replyToMessageId())));
        }

        runtime.getChatService().markRead(parts[1],
                messages.stream().filter(nonnullValue -> Objects.requireNonNull(nonnullValue).unread())
                        .map(nonnullValue -> Objects.requireNonNull(nonnullValue).messageId()).toList());
    }

    private String historyText(ConversationMessage message) {
        var file = message.attachment();
        String prefix = message.forwarded() ? "[FORWARDED] " : "";
        if (file == null)
            return prefix + message.text();
        return prefix + "[FILE " + file.fileName() + " | " + file.size() + " bytes | "
                + (file.delivered() ? "DELIVERED" : file.state()) + (file.paused() ? "/PAUSED" : "")
                + (file.delivered() && !file.localCopyAvailable() ? " | local copy removed" : "") + "]"
                + (message.text().isEmpty() ? "" : " " + message.text());
    }

    void changeConversationState(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: " + parts[0] + " <nodeId>");
        var service = runtime.getChatService();
        var current = service.conversationState(parts[1]);
        var next = switch (parts[0]) {
            case "pin" -> MessageRows.ConversationState.PINNED;
            case "archive" -> MessageRows.ConversationState.ARCHIVED;
            case "unpin" ->
                current == MessageRows.ConversationState.PINNED ? MessageRows.ConversationState.NORMAL : current;
            case "unarchive" ->
                current == MessageRows.ConversationState.ARCHIVED ? MessageRows.ConversationState.NORMAL : current;
            default -> throw new IllegalArgumentException("Invalid conversation action");
        };
        if (current != next)
            service.setConversationState(parts[1], next).toCompletableFuture().get();
        System.out.println(tr("Conversation state: ") + next);
    }

    void clearHistory(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: history-clear <nodeId>");
        System.out.println(
                tr("Warning: local messages and internal file copies will be removed; active transfers cancelled. Export any files you want to keep first."));
        System.out.print(tr("Type CLEAR to confirm: "));
        System.out.flush();
        var terminal = PasswordInput.terminal();
        String confirmation = terminal == null ? input.readLine() : terminal.readLine();
        if (!"CLEAR".equals(confirmation)) {
            System.out.println(tr("History clearance cancelled."));
            return;
        }
        int count = runtime.getChatService().clearHistory(parts[1], true).toCompletableFuture().get();
        System.out.println(tr("History cleared: ") + count + tr(" messages."));
    }

    void showChats(String[] parts, boolean archived) throws Exception {
        int limit = parts.length > 1 ? Integer.parseInt(parts[1]) : 50;
        int offset = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
        var chats = runtime.getChatService().getConversations(limit, offset, archived);

        System.out.println(ConsoleColors.bold(archived ? tr("Archived conversations") : tr("Conversations")));
        for (var chat : chats) {
            var last = chat.lastMessage();
            String preview = historyText(last).replaceAll("\\p{Cntrl}", " ").strip();
            if (preview.length() > 80) {
                int end = preview.offsetByCodePoints(0, Math.min(80, preview.codePointCount(0, preview.length())));
                preview = preview.substring(0, end) + "...";
            }

            System.out.println((chat.pinned() ? tr("[PIN] ") : "") + ConsoleColors.bold(chat.label())
                    + (chat.unreadCount() > 0 ? "  " + ConsoleColors.cyan("[" + chat.unreadCount() + tr(" unread]")) : ""));
            if (!chat.label().equals(chat.peerId())) {
                System.out.println("  " + ConsoleColors.gray(chat.peerId()));
            }
            System.out.println("  " + (last.outgoing() ? tr("YOU: ") : "") + preview + " "
                    + ConsoleColors.gray("[" + last.status() + "]"));
            System.out.println("  " + ConsoleColors.gray(Instant.ofEpochMilli(last.createdAt()).toString()));
        }
        if (chats.isEmpty()) {
            System.out.println(ConsoleColors.gray(tr("No conversations on this page.")));
        }
    }

    void markRead(String[] parts) throws Exception {
        if (parts.length != 2) {
            throw new IllegalArgumentException("Usage: read <nodeId>");
        }
        int changed = runtime.getChatService().markConversationRead(parts[1]);
        System.out.println(ConsoleColors.green(tr("Marked as read: ") + changed));
    }
}
