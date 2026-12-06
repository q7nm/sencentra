package io.github.q7nm.sencentra.gui.chat;

import java.util.Locale;

import io.github.q7nm.sencentra.gui.AttachmentSize;

public final class MessageTextCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    private static void checkAttachmentSizes() {
        Locale previous = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.GERMANY);
            check(AttachmentSize.format(0).equals("0 B"), "Empty attachment size");
            check(AttachmentSize.format(1023).equals("1023 B"), "Last byte-sized attachment");
            check(AttachmentSize.format(1024).equals("1.0 KiB"), "First KiB-sized attachment");
            check(AttachmentSize.format(1536).equals("1.5 KiB"), "Locale-independent fractional KiB");
            check(AttachmentSize.format(1048575).equals("1024.0 KiB"), "Rounding below MiB boundary");
            check(AttachmentSize.format(1048576).equals("1.0 MiB"), "First MiB-sized attachment");
            check(AttachmentSize.format(1572864).equals("1.5 MiB"), "Locale-independent fractional MiB");
            check(AttachmentSize.format(1073741824).equals("1024.0 MiB"), "Existing large-file display unit");
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, previous);
        }
    }

    public static void main(String[] args) {
        checkAttachmentSizes();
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
