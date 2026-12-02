package io.github.q7nm.spark.app;

import io.github.q7nm.spark.peer.DirectoryEntry;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public interface ContactApi {
    void addContact(String nodeId, String nickname) throws SQLException;

    void addContact(String nodeId, String nickname, String host, Integer port) throws SQLException;

    CompletableFuture<Void> addAndResolveContact(String nodeId, String nickname) throws SQLException;

    void removeContact(String nodeId) throws SQLException;

    void renameContact(String nodeId, String nickname) throws SQLException;

    void setManualAddress(String nodeId, String host, Integer port) throws SQLException;

    CompletableFuture<Void> resolveContact(String nodeId);

    List<DirectoryEntry> getContacts(String query, int limit, int offset) throws SQLException;

    List<DirectoryEntry> searchDiscovered(String query, int limit, int offset) throws SQLException;

    List<DirectoryEntry> discoveredPrefix(String query, int limit) throws SQLException;

    DirectoryEntry getEntry(String nodeId) throws SQLException;

    String getLabel(String nodeId) throws SQLException;

    Runnable subscribe(Runnable listener);
}
