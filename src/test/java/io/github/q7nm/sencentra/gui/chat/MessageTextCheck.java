package io.github.q7nm.sencentra.gui.chat;

public final class MessageTextCheck {
    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    public static void main(String[] args) {
        check(MessageText.previewEnd("") == 0, "Empty preview");
        check(MessageText.previewEnd("abc") == 3, "Short text unchanged");
        String longText = "a".repeat(262144);
        check(MessageText.previewEnd(longText) == 2000, "Bounded large preview");
        String emoji = "😀".repeat(2001);
        check(MessageText.previewEnd(emoji) == 4000, "No split surrogate");
        String lines = "a\r\n".repeat(25);
        check(MessageText.previewEnd(lines) == 58, "CRLF counted as one line break");
        check(MessageText.previewEnd("\n".repeat(25)) == 19, "Bounded line count");
        check(MessageText.singleLine("a\nb\r\u2028c", 5).equals("a b  …"), "Single line prefix");
        check(MessageText.singleLine("😀x", 1).equals("😀…"), "Unicode prefix");
        check(MessageText.singleLine(longText, 40).length() == 41, "Bounded sidebar text");
        System.out.println("Sencentra bounded message presentation checks passed");
    }
}
