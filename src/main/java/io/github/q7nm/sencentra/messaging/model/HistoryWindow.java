package io.github.q7nm.sencentra.messaging.model;

import java.util.List;
import java.util.Map;

public record HistoryWindow(List<ConversationMessage> messages,Map<String,ConversationMessage> references,
                            boolean older,boolean newer,boolean anchorFound) {
    public HistoryWindow {
        messages=List.copyOf(messages);
        references=Map.copyOf(references);
    }
}
