package io.github.q7nm.sencentra.messaging.model;

import java.util.Objects;

import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata.Presentation;

public record FileAttachment(String transferId, String fileName, String mediaType, long size, String state,
        boolean delivered, boolean outgoing, boolean localPaused, boolean remotePaused, String spoolState,
        long confirmedBytes, boolean exported, Presentation presentation) {

    public FileAttachment(String transferId, String fileName, String mediaType, long size, String state,
            boolean delivered, boolean outgoing, boolean localPaused, boolean remotePaused, String spoolState,
            long confirmedBytes, boolean exported) {
        this(transferId, fileName, mediaType, size, state, delivered, outgoing, localPaused, remotePaused, spoolState,
                confirmedBytes, exported, Presentation.DOCUMENT);
    }

    public boolean photo() {
        return presentation == Presentation.PHOTO;
    }

    public enum Phase {

        PENDING, TRANSFERRING, PAUSED, VERIFYING, DELIVERED, REJECTED, CANCELLED, EXPIRED
    }

    public FileAttachment {
        Objects.requireNonNull(presentation);
        if (size < 0 || confirmedBytes < 0 || confirmedBytes > size || delivered && confirmedBytes != size)
            throw new IllegalArgumentException("Invalid file progress");
    }

    public boolean paused() {
        return localPaused || remotePaused;
    }

    public boolean localCopyAvailable() {
        return "COMPLETE".equals(spoolState);
    }

    public Phase phase() {
        if (delivered)
            return Phase.DELIVERED;
        if (!"ACCEPTED".equals(state))
            return Phase.valueOf(state);
        if (paused())
            return Phase.PAUSED;
        return confirmedBytes == size ? Phase.VERIFYING : Phase.TRANSFERRING;
    }

    public boolean canDecide() {
        return !outgoing && phase() == Phase.PENDING;
    }

    public boolean canPause() {
        return "ACCEPTED".equals(state) && !delivered && !localPaused;
    }

    public boolean canResume() {
        return "ACCEPTED".equals(state) && !delivered && localPaused;
    }

    public boolean canCancel() {
        return !delivered && ("PENDING".equals(state) || "ACCEPTED".equals(state));
    }

    public boolean canExport() {
        return !outgoing && delivered && localCopyAvailable();
    }

    public boolean canRemove() {
        return canCancel() || delivered && localCopyAvailable();
    }
}
