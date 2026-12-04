package io.github.q7nm.sencentra.backup;

public record BackupSelection(boolean contacts, boolean settings, boolean profile,
                              boolean directory, boolean history, boolean attachments) {
    public BackupSelection {
        if (attachments && !history) throw new IllegalArgumentException("Attachments require history");
    }

    public static BackupSelection defaults() {
        return new BackupSelection(true, true, true, true, true, false);
    }
}
