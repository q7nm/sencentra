package io.github.q7nm.sencentra.gui.chat;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.gnome.gdk.Texture;
import org.gnome.glib.GLib;

import io.github.q7nm.sencentra.app.FileOperations;

final class PhotoCache {

    private static final int CAPACITY = 24, PARALLEL = 2;
    private final FileOperations files;
    private final AtomicBoolean closed;
    private final LinkedHashMap<String, Texture> images = new LinkedHashMap<>(32, 0.75f, true);
    private final Map<String, Long> failures = new HashMap<>();
    private final Set<String> pending = new HashSet<>();
    private Set<String> allowed = Set.of();

    PhotoCache(FileOperations files, AtomicBoolean closed) {
        this.files = files;
        this.closed = closed;
    }

    void retain(Set<String> ids) {
        allowed = Set.copyOf(ids);
        images.keySet().retainAll(ids);
        failures.keySet().retainAll(ids);
    }

    void clear() {
        retain(Set.of());
    }

    Texture get(String id) {
        return images.get(id);
    }

    boolean failed(String id) {
        Long next = failures.get(id);
        if (next == null)
            return false;
        if (System.nanoTime() - next < 0)
            return true;
        failures.remove(id);
        return false;
    }

    void request(String peer, String id) {
        if (closed.get() || !allowed.contains(id) || images.containsKey(id) || pending.contains(id)
                || pending.size() >= PARALLEL || failed(id))
            return;
        pending.add(id);
        try {
            files.thumbnailImage(peer, id).whenComplete((bytes, error) -> {
                if (closed.get()) {
                    wipe(bytes);
                    return;
                }
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    pending.remove(id);
                    try {
                        if (closed.get() || !allowed.contains(id))
                            return false;
                        if (error != null || bytes == null || bytes.length == 0) {
                            fail(id);
                            return false;
                        }
                        Texture image = Texture.fromBytes(bytes);
                        images.put(id, image);
                        while (images.size() > CAPACITY)
                            images.remove(images.keySet().iterator().next());
                        failures.remove(id);
                    } catch (Exception invalid) {
                        fail(id);
                    } finally {
                        wipe(bytes);
                    }
                    return false;
                });
            });
        } catch (RuntimeException error) {
            pending.remove(id);
            fail(id);
        }
    }

    private void fail(String id) {
        if (failures.size() >= CAPACITY && !failures.containsKey(id))
            failures.remove(failures.keySet().iterator().next());
        failures.put(id, System.nanoTime() + 30_000_000_000L);
    }

    private static void wipe(byte[] data) {
        if (data != null)
            Arrays.fill(data, (byte) 0);
    }
}
