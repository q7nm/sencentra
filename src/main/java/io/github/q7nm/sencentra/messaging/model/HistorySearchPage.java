package io.github.q7nm.sencentra.messaging.model;

import java.util.List;

public record HistorySearchPage(List<Hit> hits, Cursor next, int scanned) {
    public HistorySearchPage {
        hits = List.copyOf(hits);
    }

    public record Cursor(long createdAt, String messageId) {
        public Cursor {
            if (messageId == null || messageId.isBlank() || messageId.length() > 256)
                throw new IllegalArgumentException("Invalid history cursor");
        }
    }

    public record Hit(String messageId, String peerId, long createdAt, boolean outgoing,
                      String status, long revision, String preview, String fileName) {}
}
