package io.github.q7nm.sencentra.gui.widgets;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import org.gnome.gdk.Texture;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Overlay;
import org.gnome.gtk.Picture;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import org.gnome.gtk.Widget;

public final class AvatarView {

    private static final Map<Integer, byte[]> DEFAULTS = new HashMap<>();
    private final Overlay root = new Overlay();
    private final Stack images = new Stack();
    private final Picture[] pictures = { new Picture(), new Picture() };
    private byte[] shown, queued;
    private final Texture[] textures = new Texture[2];
    private boolean completionQueued;
    private int index;

    public AvatarView(int size) {
        Box bounds = new Box(Orientation.VERTICAL, 0);
        bounds.setSizeRequest(size, size);
        root.setChild(bounds);
        root.setHalign(Align.CENTER);
        root.setValign(Align.CENTER);
        for (int i = 0; i < pictures.length; i++) {
            Picture picture = pictures[i];
            picture.setCanShrink(true);
            picture.setHalign(Align.FILL);
            picture.setValign(Align.FILL);
            images.addNamed(picture, Integer.toString(i));
        }
        images.setVisibleChildName("0");
        root.addOverlay(images);
        root.setMeasureOverlay(images, false);
        images.onNotify("transition-running", ignored -> {
            if (!images.getTransitionRunning())
                scheduleCompletion();
        });
        byte[] fallback = DEFAULTS.get(size);
        if (fallback == null) {
            fallback = defaultImage(size);
            if (fallback != null)
                DEFAULTS.put(size, fallback);
        }
        setImage(fallback);
    }

    public Widget widget() {
        return root;
    }

    private static byte[] defaultImage(int size) {
        try {
            return AvatarImages.render(null, null, null, Math.min(128, Math.max(16, size * 2)));
        } catch (Exception error) {
            return null;
        }
    }

    public void setImage(byte[] png) {
        if (png == null)
            return;
        if (images.getTransitionRunning()) {
            queued = Arrays.equals(shown, png) ? null : png;
            return;
        }
        queued = null;
        if (Arrays.equals(shown, png))
            return;
        try {
            Texture texture = Texture.fromBytes(png);
            boolean animate = shown != null && root.getMapped();
            shown = png;
            if (!animate) {
                textures[index] = texture;
                pictures[index].setPaintable(textures[index]);
            } else {
                index = 1 - index;
                textures[index] = texture;
                pictures[index].setPaintable(textures[index]);
                images.setVisibleChildFull(Integer.toString(index), StackTransitionType.CROSSFADE);
            }
            if (!images.getTransitionRunning())
                scheduleCompletion();
        } catch (Exception ignored) {
        }
    }

    private void scheduleCompletion() {
        if (completionQueued || queued == null)
            return;
        completionQueued = true;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            completionQueued = false;
            if (images.getTransitionRunning())
                return false;
            byte[] next = queued;
            queued = null;
            if (next != null)
                setImage(next);
            return false;
        });
    }
}
