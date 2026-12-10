package io.github.q7nm.sencentra.gui.chat;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

final class ChatDrafts {

    private static final int LIMIT = 64;

    record Draft(String text, String reply, String edit, String original, String description) {
    }

    record Preview(String text, long order) {
    }

    private final Map<String, Draft> drafts = new LinkedHashMap<>();
    private final Map<String, Preview> previews = new LinkedHashMap<>();
    private long order;

    boolean save(String peer, Draft draft) {
        if (draft.text().isEmpty() && draft.reply() == null && draft.edit() == null) {
            remove(peer);
            return true;
        }
        if (!drafts.containsKey(peer) && drafts.size() >= LIMIT)
            return false;
        Draft previous = drafts.put(peer, draft);
        String text = draft.edit() == null ? draft.text() : draft.original();
        if (text == null || text.isBlank())
            previews.remove(peer);
        else if (!Objects.equals(previous, draft) || !previews.containsKey(peer))
            previews.put(peer, new Preview(MessageText.singleLine(text, 80), ++order));
        return true;
    }

    Draft restore(String peer) {
        return drafts.get(peer);
    }

    boolean remove(String peer) {
        drafts.remove(peer);
        return previews.remove(peer) != null;
    }

    Map<String, Preview> previews() {
        return Map.copyOf(previews);
    }
}
