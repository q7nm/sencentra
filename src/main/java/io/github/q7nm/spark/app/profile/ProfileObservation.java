package io.github.q7nm.spark.app.profile;

import java.util.Optional;

public record ProfileObservation(Optional<ProfileDetails> details,boolean withdrawn,boolean avatarAbsent,boolean avatarKnown) {}
