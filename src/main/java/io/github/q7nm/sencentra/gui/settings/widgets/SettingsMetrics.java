package io.github.q7nm.sencentra.gui.settings.widgets;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.Locale;

import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.ProgressBar;

import io.github.q7nm.sencentra.gui.widgets.UiUpdates;

public final class SettingsMetrics {

    private SettingsMetrics() {
    }

    public static final class Metric {

        private final Box widget = new Box(Orientation.VERTICAL, 4);
        private final Label count = label("—");

        public Metric(String title) {
            widget.addCssClass("sencentra-metric");
            count.addCssClass("title-2");
            Label caption = label(title);
            caption.addCssClass("dim-label");
            widget.append(count);
            widget.append(caption);
        }

        public Box widget() {
            return widget;
        }

        public void set(long value) {
            UiUpdates.text(count, Long.toString(value));
        }
    }

    public static final class Detail {

        private final Box widget = new Box(Orientation.HORIZONTAL, 12);
        private final Label amount = label("—");

        public Detail(String title) {
            Label caption = label(title);
            caption.addCssClass("dim-label");
            caption.setHexpand(true);
            amount.setHalign(Align.END);
            widget.append(caption);
            widget.append(amount);
        }

        public Box widget() {
            return widget;
        }

        public void set(String value) {
            UiUpdates.text(amount, value);
        }
    }

    public static final class Usage {

        private final Box widget = new Box(Orientation.VERTICAL, 6);
        private final Detail amount;
        private final ProgressBar bar = new ProgressBar();
        private final Label percent = label("—");
        private final boolean warnAtLimit;

        public Usage(String title, boolean warnAtLimit) {
            this.warnAtLimit = warnAtLimit;
            amount = new Detail(title);
            widget.append(amount.widget());
            bar.addCssClass("sencentra-usage");
            bar.setHexpand(true);
            widget.append(bar);
            percent.addCssClass("dim-label");
            widget.append(percent);
        }

        public Box widget() {
            return widget;
        }

        public void set(long used, long limit) {
            amount.set(SettingsForm.size(used) + " / " + SettingsForm.size(limit));
            double ratio = limit > 0 ? Math.max(0, used / (double) limit) : 0;
            UiUpdates.css(bar, "error", warnAtLimit && ratio >= 0.95);
            UiUpdates.css(bar, "warning", warnAtLimit && ratio >= 0.8 && ratio < 0.95);
            bar.setFraction(Math.min(1, ratio));
            UiUpdates.text(percent, limit > 0 ? String.format(Locale.ROOT, "%.1f%% used", ratio * 100)
                    : used > 0 ? tr("No capacity; existing data remains") : tr("No capacity"));
        }
    }
}
