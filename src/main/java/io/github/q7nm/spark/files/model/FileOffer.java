package io.github.q7nm.spark.files.model;

import io.github.q7nm.spark.files.crypto.FileManifest;

public record FileOffer(FileManifest manifest, State state, boolean outgoing) {

    public enum State { PENDING, ACCEPTED, REJECTED }
}
