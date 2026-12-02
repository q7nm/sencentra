package io.github.q7nm.spark.app;

import io.github.q7nm.spark.messaging.HistoryExport;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.messaging.model.ConversationSummary;
import io.github.q7nm.spark.messaging.model.HistorySearchPage;
import io.github.q7nm.spark.routing.Route;
import io.github.q7nm.spark.storage.messaging.MessageStorage;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public interface ChatApi {
    CompletableFuture<Void> prepareConversation(String destinationId);

    CompletableFuture<String> sendMessage(String destinationId, String text);

    CompletableFuture<String> sendMessage(String destinationId, String text, String replyToMessageId);

    CompletableFuture<String> sendMessage(String destinationId, String text, String replyToMessageId, boolean markEarlierRead);

    CompletionStage<String> retryText(String peer,String id);

    CompletionStage<String> forwardText(String peer,String id,String destination);

    CompletableFuture<Boolean> setTyping(String peerId, boolean active);

    Set<String> getTypingPeers();

    CompletableFuture<Long> editMessage(String destinationId, String messageId, String text);

    CompletableFuture<Boolean> deleteMessage(String peerId, String messageId, boolean forEveryone);

    Optional<Route> findRoute(String destinationId);

    boolean hasSecureSession(String destinationId);

    CompletionStage<HistorySearchPage> searchHistory(String peerId, String query, int limit, HistorySearchPage.Cursor before);

    CompletionStage<HistoryExport.Result> exportHistory(String peerId, Path destination, HistoryExport.Format format, boolean confirmPlaintext);

    List<ConversationMessage> getConversationHistory(String peerId, int limit) throws Exception;

    List<ConversationMessage> getConversationHistory(String peerId, int limit, int offset) throws Exception;

    List<ConversationMessage> getConversationHistoryPrefix(String peerId,int limit) throws Exception;

    OptionalInt historyOffset(String peerId, String messageId) throws SQLException;

    CompletionStage<Integer> clearHistory(String peerId,boolean confirmed);

    CompletionStage<Void> setConversationState(String peerId, MessageStorage.ConversationState state);

    MessageStorage.ConversationState conversationState(String peerId) throws SQLException;

    long archivedUnreadCount() throws SQLException;

    List<ConversationSummary> getConversations(int limit,int offset,boolean archived) throws Exception;

    List<ConversationSummary> getConversations(int limit, int offset) throws Exception;

    int markRead(String peerId, List<String> messageIds) throws SQLException;

    int markConversationRead(String peerId) throws SQLException;
}
