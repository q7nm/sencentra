package io.github.q7nm.spark.files.model;

import io.github.q7nm.spark.files.crypto.FileManifest;

public record FileOffer(FileManifest manifest, State state, boolean outgoing, boolean paused) {

    public enum State { PENDING, ACCEPTED, REJECTED, CANCELLED, EXPIRED }
}
