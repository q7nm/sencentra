package io.github.q7nm.spark.messaging.model;

public record FileAttachment(String transferId, String fileName, String mediaType, long size,
        String state, boolean delivered, boolean outgoing, boolean localPaused, boolean remotePaused,
        String spoolState, long confirmedBytes, boolean exported) {

    public enum Phase { PENDING, TRANSFERRING, PAUSED, VERIFYING, DELIVERED, REJECTED, CANCELLED, EXPIRED }

    public FileAttachment {
        if(size<0 || confirmedBytes<0 || confirmedBytes>size || delivered && confirmedBytes!=size)
            throw new IllegalArgumentException("Invalid file progress");
    }

    public boolean paused() { return localPaused || remotePaused; }
    public boolean localCopyAvailable() { return "COMPLETE".equals(spoolState); }

    public Phase phase() {
        if(delivered) return Phase.DELIVERED;
        if(!"ACCEPTED".equals(state)) return Phase.valueOf(state);
        if(paused()) return Phase.PAUSED;
        return confirmedBytes==size ? Phase.VERIFYING : Phase.TRANSFERRING;
    }

    public boolean canDecide() { return !outgoing && phase()==Phase.PENDING; }
    public boolean canPause() { return "ACCEPTED".equals(state) && !delivered && !localPaused; }
    public boolean canResume() { return "ACCEPTED".equals(state) && !delivered && localPaused; }
    public boolean canCancel() { return !delivered && ("PENDING".equals(state) || "ACCEPTED".equals(state)); }
    public boolean canExport() { return !outgoing && delivered && localCopyAvailable(); }
    public boolean canRemove() { return canCancel() || delivered && localCopyAvailable(); }
}
