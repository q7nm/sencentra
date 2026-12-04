package io.github.q7nm.sencentra.gui.widgets;

import org.gnome.gtk.ProgressBar;
import org.gnome.gtk.Widget;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import java.util.WeakHashMap;

public final class GtkMotion {
    public static final int SHORT = 160;
    public static final int PAGE = 220;
    public static final int PROGRESS = 240;
    private static final WeakHashMap<Widget, Integer> fades = new WeakHashMap<>();
    private static final WeakHashMap<Widget, Boolean> fadeHooks = new WeakHashMap<>();

    private GtkMotion() {
    }

    public static void slide(Stack stack, String page, boolean forward) {
        if (page.equals(stack.getVisibleChildName()))
            return;
        stack.setVisibleChildFull(page, forward ? StackTransitionType.SLIDE_LEFT : StackTransitionType.SLIDE_RIGHT);
    }

    private static boolean enabled(Widget widget) {
        try {
            return Boolean.TRUE.equals(widget.getSettings().getProperty("gtk-enable-animations"));
        } catch (RuntimeException error) {
            return false;
        }
    }

    private static double ease(double t) {
        return 1 - Math.pow(1 - Math.min(1, Math.max(0, t)), 3);
    }

    public static void fadeIn(Widget widget, int durationMillis) {
        Integer old = fades.remove(widget);
        if (old != null)
            widget.removeTickCallback(old);
        if (!widget.getMapped() || !enabled(widget)) {
            widget.setOpacity(1);
            return;
        }
        if (!fadeHooks.containsKey(widget)) {
            fadeHooks.put(widget, true);
            widget.onUnmap(() -> {
                Integer active = fades.remove(widget);
                if (active != null)
                    widget.removeTickCallback(active);
                widget.setOpacity(1);
            });
        }
        widget.setOpacity(0.35);
        long[] start = { -1 };
        int id = widget.addTickCallback((current, clock) -> {
            if (start[0] < 0)
                start[0] = clock.getFrameTime();
            double t = (clock.getFrameTime() - start[0]) / (durationMillis * 1000.0);
            if (!enabled(current) || t >= 1) {
                current.setOpacity(1);
                fades.remove(current);
                return false;
            }
            current.setOpacity(0.35 + 0.65 * ease(t));
            return true;
        });
        fades.put(widget, id);
    }

    public static final class Progress {
        private final ProgressBar bar;
        private double target;
        private double from;
        private long started = -1;
        private int callback;
        private boolean running;

        public Progress(ProgressBar bar) {
            this.bar = bar;
            bar.onUnmap(() -> {
                if (running)
                    bar.removeTickCallback(callback);
                running = false;
                bar.setFraction(target);
            });
        }

        public void set(double value) {
            double next = Math.max(0, Math.min(1, value));
            if (!Double.isFinite(next) || Double.compare(target, next) == 0)
                return;
            target = next;
            if (!bar.getMapped() || !enabled(bar)) {
                if (running)
                    bar.removeTickCallback(callback);
                running = false;
                bar.setFraction(target);
                return;
            }
            from = bar.getFraction();
            started = -1;
            if (running)
                return;
            running = true;
            callback = bar.addTickCallback((current, clock) -> {
                if (started < 0)
                    started = clock.getFrameTime();
                double t = (clock.getFrameTime() - started) / (PROGRESS * 1000.0);
                if (!enabled(current) || t >= 1) {
                    bar.setFraction(target);
                    running = false;
                    return false;
                }
                bar.setFraction(from + (target - from) * ease(t));
                return true;
            });
        }
    }
}
