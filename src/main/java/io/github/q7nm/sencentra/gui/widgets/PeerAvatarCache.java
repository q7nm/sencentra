package io.github.q7nm.sencentra.gui.widgets;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.profile.ProfileCache;

public final class PeerAvatarCache {

    private final int size, capacity;

    public PeerAvatarCache(int size) {
        this(size, 128);
    }

    public PeerAvatarCache(int size, int capacity) {
        this.size = size;
        this.capacity = capacity;
    }

    public void retainPeers(Set<String> peers) {
        cache.keySet().retainAll(peers);
    }

    private record Cached(String label, byte[] fingerprint, byte[] png) {
    }

    private final LinkedHashMap<String, Cached> cache = new LinkedHashMap<>(128, 0.75f, true);

    public byte[] peer(NodeRuntime runtime, String peer, String label) {
        return peer(peer, label, runtime.observePeerProfile(peer));
    }

    public byte[] peer(String peer, String label, ProfileCache.Observation observation) {
        var profile = observation.details().orElse(null);
        Cached previous = cache.get(peer);
        if (profile == null && !observation.avatarAbsent() && previous != null && previous.fingerprint() != null)
            return previous.png();
        if (profile == null && observation.avatarKnown() && previous == null)
            return null;
        return render(peer, label, profile == null ? null : profile.avatar());
    }

    public byte[] self(NodeRuntime runtime, String peer, String label) {
        try {
            return render(peer, label, runtime.getProfileService().get().avatar());
        } catch (Exception error) {
            Cached previous = cache.get(peer);
            return previous == null ? null : previous.png();
        }
    }

    public byte[] render(String peer, String label, byte[] source) {
        Cached previous = cache.get(peer);
        String name = label == null || label.equals(peer) ? null : label;
        byte[] png, fingerprint;
        try {
            fingerprint = source == null ? null : MessageDigest.getInstance("SHA-256").digest(source);
            if (previous != null && Arrays.equals(previous.fingerprint(), fingerprint)
                    && (source != null || Objects.equals(previous.label(), label)))
                return previous.png();
            png = AvatarImages.render(source, name, peer, size);
        } catch (IOException | NoSuchAlgorithmException | RuntimeException error) {
            return previous == null ? null : previous.png();
        }
        cache.put(peer, new Cached(label, fingerprint, png));
        if (cache.size() > capacity)
            cache.pollFirstEntry();
        return png;
    }
}
