package io.github.q7nm.sencentra.gui.widgets;

import org.gnome.adw.Toast;
import org.gnome.adw.ToastOverlay;
import org.gnome.gtk.Widget;

public final class ToastFeedback {

    private final ToastOverlay overlay = new ToastOverlay();
    private Toast active;

    public ToastOverlay wrap(Widget child) {
        overlay.setVexpand(true);
        overlay.setHexpand(true);
        overlay.setChild(child);
        return overlay;
    }

    public void show(String message) {
        if (message == null || message.isBlank())
            return;
        if (active != null && message.equals(active.getTitle())) {
            overlay.addToast(active);
            return;
        }
        dismiss();
        var toast = new Toast();
        toast.setUseMarkup(false);
        toast.setTitle(message);
        active = toast;
        toast.onDismissed(() -> {
            if (active == toast)
                active = null;
        });
        overlay.addToast(toast);
    }

    public void dismiss() {
        if (active != null)
            active.dismiss();
    }
}
