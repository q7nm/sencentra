package io.github.q7nm.spark.app;

import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.messaging.model.ConversationSummary;
import io.github.q7nm.spark.routing.Route;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

public interface ChatApi {
    CompletableFuture<Void> prepareConversation(String destinationId);

    CompletableFuture<String> sendMessage(String destinationId, String text);

    CompletableFuture<String> sendMessage(String destinationId, String text, String replyToMessageId);

    CompletableFuture<String> sendMessage(String destinationId, String text, String replyToMessageId, boolean markEarlierRead);

    java.util.concurrent.CompletionStage<String> retryText(String peer,String id);

    java.util.concurrent.CompletionStage<String> forwardText(String peer,String id,String destination);

    CompletableFuture<Boolean> setTyping(String peerId, boolean active);

    java.util.Set<String> getTypingPeers();

    CompletableFuture<Long> editMessage(String destinationId, String messageId, String text);

    CompletableFuture<Boolean> deleteMessage(String peerId, String messageId, boolean forEveryone);

    Optional<Route> findRoute(String destinationId);

    boolean hasSecureSession(String destinationId);

    java.util.concurrent.CompletionStage<io.github.q7nm.spark.messaging.model.HistorySearchPage> searchHistory(String peerId, String query, int limit, io.github.q7nm.spark.messaging.model.HistorySearchPage.Cursor before);

    java.util.concurrent.CompletionStage<io.github.q7nm.spark.messaging.HistoryExport.Result> exportHistory(String peerId, java.nio.file.Path destination, io.github.q7nm.spark.messaging.HistoryExport.Format format, boolean confirmPlaintext);

    List<ConversationMessage> getConversationHistory(String peerId, int limit) throws Exception;

    List<ConversationMessage> getConversationHistory(String peerId, int limit, int offset) throws Exception;

    List<ConversationMessage> getConversationHistoryPrefix(String peerId,int limit) throws Exception;

    java.util.OptionalInt historyOffset(String peerId, String messageId) throws SQLException;

    java.util.concurrent.CompletionStage<Integer> clearHistory(String peerId,boolean confirmed);

    java.util.concurrent.CompletionStage<Void> setConversationState(String peerId, io.github.q7nm.spark.storage.messaging.MessageStorage.ConversationState state);

    io.github.q7nm.spark.storage.messaging.MessageStorage.ConversationState conversationState(String peerId) throws SQLException;

    long archivedUnreadCount() throws SQLException;

    List<ConversationSummary> getConversations(int limit,int offset,boolean archived) throws Exception;

    List<ConversationSummary> getConversations(int limit, int offset) throws Exception;

    int markRead(String peerId, List<String> messageIds) throws SQLException;

    int markConversationRead(String peerId) throws SQLException;
}
