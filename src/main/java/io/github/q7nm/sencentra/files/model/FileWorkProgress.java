package io.github.q7nm.sencentra.files.model;

import java.io.InterruptedIOException;

@FunctionalInterface
public interface FileWorkProgress {

    enum Phase {

        QUEUED, COMPRESSING, HASHING, ENCRYPTING, VERIFYING, PUBLISHING, EXPORTING, APPLYING
    }

    FileWorkProgress NONE = (phase, done, total) -> {
    };

    void update(Phase phase, long done, long total);

    static void report(FileWorkProgress progress, Phase phase, long done, long total) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("File operation interrupted");
        progress.update(phase, done, total);
        if (Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("File operation interrupted");
    }
}
