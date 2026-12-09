package io.github.q7nm.sencentra.gui.chat;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.gui.AttachmentSize;

@Tag("unit")
@Tag("message-copy")
@Timeout(180)
final class MessageTextTest {

    private static void checkAttachmentSizes() {
        Locale previous = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.GERMANY);
            assertTrue(AttachmentSize.format(0).equals("0 B"), "Empty attachment size");
            assertTrue(AttachmentSize.format(1023).equals("1023 B"), "Last byte-sized attachment");
            assertTrue(AttachmentSize.format(1024).equals("1.0 KiB"), "First KiB-sized attachment");
            assertTrue(AttachmentSize.format(1536).equals("1.5 KiB"), "Locale-independent fractional KiB");
            assertTrue(AttachmentSize.format(1048575).equals("1024.0 KiB"), "Rounding below MiB boundary");
            assertTrue(AttachmentSize.format(1048576).equals("1.0 MiB"), "First MiB-sized attachment");
            assertTrue(AttachmentSize.format(1572864).equals("1.5 MiB"), "Locale-independent fractional MiB");
            assertTrue(AttachmentSize.format(1073741824).equals("1024.0 MiB"), "Existing large-file display unit");
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, previous);
        }
    }

    @Test
    void boundsAndNormalizesMessageText() {
        checkAttachmentSizes();
        assertTrue(MessageText.previewEnd("") == 0, "Empty preview");
        assertTrue(MessageText.previewEnd("abc") == 3, "Short text unchanged");
        String longText = "a".repeat(262144);
        assertTrue(MessageText.previewEnd(longText) == 2000, "Bounded large preview");
        String emoji = "😀".repeat(2001);
        assertTrue(MessageText.previewEnd(emoji) == 4000, "No split surrogate");
        String lines = "a\r\n".repeat(25);
        assertTrue(MessageText.previewEnd(lines) == 58, "CRLF counted as one line break");
        assertTrue(MessageText.previewEnd("\n".repeat(25)) == 19, "Bounded line count");
        assertTrue(MessageText.singleLine("a\nb\r\u2028c", 5).equals("a b  …"), "Single line prefix");
        assertTrue(MessageText.singleLine("😀x", 1).equals("😀…"), "Unicode prefix");
        assertTrue(MessageText.singleLine(longText, 40).length() == 41, "Bounded sidebar text");
    }
}
