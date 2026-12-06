package io.github.q7nm.sencentra.gui;

import java.util.Locale;

public final class AttachmentSize {

    private AttachmentSize() {
    }

    public static String format(long value) {
        if (value < 1024)
            return value + " B";
        if (value < 1024 * 1024)
            return String.format(Locale.ROOT, "%.1f KiB", value / 1024.0);
        return String.format(Locale.ROOT, "%.1f MiB", value / (1024.0 * 1024));
    }
}
