package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.gui.chat.MessageText.preview;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import io.github.q7nm.sencentra.app.FileOperations;
import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.chat.ChatDrafts.Preview;
import io.github.q7nm.sencentra.gui.chat.ChatSidebar.Row;
import io.github.q7nm.sencentra.messaging.model.ConversationSummary;
import io.github.q7nm.sencentra.messaging.model.HistoryWindow;
import io.github.q7nm.sencentra.peer.DirectoryEntry;
import io.github.q7nm.sencentra.storage.messaging.MessageRows.ConversationState;

final class ChatSnapshotLoader {

    static final int HISTORY_WINDOW = 100;

    enum Mode {

        CHATS, CONTACTS, ARCHIVE
    }

    static final int SIDEBAR = 1, HISTORY = 2, PROFILE = 4, NETWORK = 8, OPERATIONS = 16;
    static final int ALL = SIDEBAR | HISTORY | PROFILE | NETWORK | OPERATIONS;

    record SidebarRequest(Mode mode, String query, int limit, long generation, Map<String, Preview> drafts) {
    }

    record HistoryRequest(String peerId, long generation, String anchor, String fallback, int newerCount,
            String target) {
    }

    record Request(SidebarRequest sidebar, HistoryRequest history) {
    }

    record SidebarSnapshot(List<Row> rows, boolean more, long archiveUnread) {
    }

    record ProfileSnapshot(String name, byte[] selfAvatar, String peerLabel, String peerStatus, byte[] peerAvatar) {
    }

    record NetworkSnapshot(int connected, int port) {
    }

    record Snapshot(SidebarSnapshot sidebar, HistoryWindow history, ProfileSnapshot profile, NetworkSnapshot network,
            List<FileOperations.Snapshot> operations, int failed) {
    }

    private final NodeRuntime runtime;
    private final String localId;
    private final SidebarAvatars avatars = new SidebarAvatars();

    ChatSnapshotLoader(NodeRuntime runtime, String localId) {
        this.runtime = runtime;
        this.localId = localId;
    }

    Snapshot load(Request request, int areas) {
        SidebarSnapshot sidebarResult = null;
        HistoryWindow historyResult = null;
        ProfileSnapshot profileResult = null;
        NetworkSnapshot networkResult = null;
        List<FileOperations.Snapshot> operationsResult = null;
        int failed = 0;
        if ((areas & SIDEBAR) != 0) {
            try {
                sidebarResult = loadSidebar(request.sidebar());
            } catch (Exception failure) {
                failed |= SIDEBAR;
            }
        }
        if ((areas & HISTORY) != 0) {
            try {
                historyResult = loadHistory(request.history());
            } catch (Exception failure) {
                failed |= HISTORY;
            }
        }
        if ((areas & PROFILE) != 0) {
            try {
                profileResult = loadProfile(request.history().peerId());
            } catch (Exception failure) {
                failed |= PROFILE;
            }
        }
        if ((areas & NETWORK) != 0) {
            try {
                networkResult = new NetworkSnapshot(runtime.getConnectedPeerCount(), runtime.getPort());
            } catch (RuntimeException failure) {
                failed |= NETWORK;
            }
        }
        if ((areas & OPERATIONS) != 0) {
            try {
                operationsResult = List.copyOf(runtime.getFileOperations().operations());
            } catch (RuntimeException failure) {
                failed |= OPERATIONS;
            }
        }
        return new Snapshot(sidebarResult, historyResult, profileResult, networkResult, operationsResult, failed);
    }

    private SidebarSnapshot loadSidebar(SidebarRequest request) throws Exception {
        List<Row> entries;
        if (request.mode() == Mode.CONTACTS) {
            List<DirectoryEntry> found = runtime.getContactService().contactsPrefix(request.query(),
                    request.limit() + 1);
            entries = new ArrayList<>(found.size());
            for (DirectoryEntry entry : found) {
                entries.add(new Row(entry.nodeId(), entry.label(), tr("Checking…"), 0, false, 0, false,
                        avatars.peer(runtime, entry.nodeId(), entry.label())));
            }
        } else {
            boolean archived = request.mode() == Mode.ARCHIVE;
            var drafts = request.drafts();
            int extra = Math.min(drafts.size(), Integer.MAX_VALUE - request.limit() - 1);
            List<ConversationSummary> found = runtime.getChatService()
                    .getConversationsPrefix(request.limit() + 1 + extra, archived, drafts.keySet());
            var ordered = new ArrayList<Row>();
            var seen = new HashSet<String>();
            for (var entry : found) {
                seen.add(entry.peerId());
                Preview draft = drafts.get(entry.peerId());
                ordered.add(new Row(entry.peerId(), entry.label(),
                        entry.lastMessage() == null ? tr("No messages yet")
                                : (entry.lastMessage().outgoing() ? tr("You: ") : "") + preview(entry.lastMessage()),
                        entry.unreadCount(), entry.pinned(),
                        entry.lastMessage() == null ? 0 : entry.lastMessage().createdAt(), false,
                        avatars.peer(runtime, entry.peerId(), entry.label()), draft == null ? null : draft.text()));
            }
            for (var entry : drafts.entrySet()) {
                String peer = entry.getKey();
                if (seen.contains(peer))
                    continue;
                ConversationState state = runtime.getChatService().conversationState(peer);
                if ((state == ConversationState.ARCHIVED) != archived)
                    continue;
                String label = runtime.getPeerLabel(peer);
                ordered.add(new Row(peer, label, tr("No messages yet"), 0, state == ConversationState.PINNED, 0, false,
                        avatars.peer(runtime, peer, label), entry.getValue().text()));
            }
            ordered.sort(Comparator.comparing((Row row) -> Objects.requireNonNull(row).pinned()).reversed()
                    .thenComparing(Comparator.comparingLong((Row row) -> {
                        Preview draft = drafts.get(row.peerId());
                        return draft == null ? 0 : draft.order();
                    }).reversed()));
            entries = ordered;
        }
        return new SidebarSnapshot(List.copyOf(entries.subList(0, Math.min(request.limit(), entries.size()))),
                entries.size() > request.limit(), runtime.getChatService().archivedUnreadCount());
    }

    private HistoryWindow loadHistory(HistoryRequest request) throws Exception {
        if (request.peerId() == null)
            return new HistoryWindow(List.of(), Map.of(), false, false, true);
        return runtime.getChatService().getHistoryWindow(request.peerId(), HISTORY_WINDOW, request.anchor(),
                request.fallback(), request.newerCount());
    }

    private ProfileSnapshot loadProfile(String peer) throws Exception {
        String name = runtime.getProfileName();
        String peerLabel = peer == null ? null : runtime.getPeerLabel(peer);
        return new ProfileSnapshot(name, avatars.self(runtime, localId, name), peerLabel,
                peer == null ? null : peerStatus(peer), peer == null ? null : avatars.peer(runtime, peer, peerLabel));
    }

    private String peerStatus(String peer) throws Exception {
        var entry = runtime.getContactService().getEntry(peer);
        if (!entry.discovered())
            return tr("Node not yet discovered");
        return runtime.getCachedPeerProfile(peer).map(profile -> Objects.requireNonNull(profile).status()).orElse(null);
    }
}
