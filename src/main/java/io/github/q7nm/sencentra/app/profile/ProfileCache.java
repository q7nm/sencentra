package io.github.q7nm.sencentra.app.profile;

import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Optional;

public final class ProfileCache {

    public record Observation(Optional<ProfileDetails> details, boolean withdrawn, boolean avatarAbsent,
            boolean avatarKnown) {
    }

    private enum AvatarState {

        WITHDRAWN, NO_AVATAR, HAS_AVATAR
    }

    private final int capacity, stateCapacity;
    private final LinkedHashMap<String, ProfileDetails> profiles = new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashMap<String, AvatarState> states = new LinkedHashMap<>(16, 0.75f, true);

    public ProfileCache(int capacity, int stateCapacity) {
        if (capacity < 1 || stateCapacity < capacity)
            throw new IllegalArgumentException("Invalid profile cache capacity");
        this.capacity = capacity;
        this.stateCapacity = stateCapacity;
    }

    public synchronized Observation observe(String peer) {
        ProfileDetails profile = profiles.get(peer);
        AvatarState state = states.get(peer);
        return new Observation(Optional.ofNullable(profile), state == AvatarState.WITHDRAWN,
                state == AvatarState.WITHDRAWN || state == AvatarState.NO_AVATAR
                        || profile != null && !profile.hasAvatar(),
                state == AvatarState.HAS_AVATAR || profile != null && profile.hasAvatar());
    }

    public synchronized boolean update(String peer, Optional<? extends ProfileDetails> result) {
        Observation before = observe(peer);
        if (result.isEmpty()) {
            profiles.remove(peer);
            states.put(peer, AvatarState.WITHDRAWN);
        } else {
            ProfileDetails value = Objects.requireNonNull(result.orElseThrow());
            if (!Objects.equals(before.details().orElse(null), value))
                profiles.put(peer, value);
            if (value.hasAvatar())
                states.put(peer, AvatarState.HAS_AVATAR);
            else
                states.put(peer, AvatarState.NO_AVATAR);
        }
        while (profiles.size() > capacity)
            profiles.pollFirstEntry();
        while (states.size() > stateCapacity)
            states.pollFirstEntry();
        return !before.equals(observe(peer));
    }

    public synchronized void clear() {
        profiles.clear();
        states.clear();
    }
}
