package io.github.q7nm.sencentra.gui.chat;

import io.github.q7nm.sencentra.messaging.model.ConversationMessage;

/** Limits layout work without modifying stored message text. */
final class MessageText {
    private static final int PREVIEW_CODE_POINTS = 2000;
    private static final int PREVIEW_LINES = 20;

    private MessageText() {
    }

    static int previewEnd(String text) {
        int offset = 0, count = 0, lines = 1;
        while (offset < text.length() && count < PREVIEW_CODE_POINTS) {
            int cp = text.codePointAt(offset);
            if (lineBreak(cp) && !(cp == '\n' && offset > 0 && text.charAt(offset - 1) == '\r')
                    && ++lines > PREVIEW_LINES)
                break;
            offset += Character.charCount(cp);
            count++;
        }
        return offset;
    }

    static String singleLine(String text, int max) {
        if (text == null)
            return "";
        StringBuilder preview = new StringBuilder();
        int offset = 0;
        for (int count = 0; offset < text.length() && count < max; count++) {
            int cp = text.codePointAt(offset);
            preview.appendCodePoint(Character.isISOControl(cp) || lineBreak(cp) ? ' ' : cp);
            offset += Character.charCount(cp);
        }
        if (offset < text.length())
            preview.append('…');
        return preview.toString();
    }

    static String preview(ConversationMessage message) {
        if (message == null)
            return "";
        String text = message.attachment() != null ? "File: " + message.attachment().fileName() : message.text();
        return singleLine(text, 40);
    }

    private static boolean lineBreak(int cp) {
        return cp == '\r' || cp == '\n' || cp == 0x85 || cp == 0x2028 || cp == 0x2029;
    }
}
