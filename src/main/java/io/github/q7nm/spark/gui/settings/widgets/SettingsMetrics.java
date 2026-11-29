package io.github.q7nm.spark.gui.settings.widgets;

import io.github.q7nm.spark.gui.widgets.GtkMotion;
import org.gnome.gtk.*;
import java.util.Locale;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.label;

public final class SettingsMetrics {
    private SettingsMetrics() {}

    public static final class Metric {
        private final Box widget=new Box(Orientation.VERTICAL,4);
        private final Label count=label("—");
        public Metric(String title) {
            widget.addCssClass("spark-metric");
            count.addCssClass("title-2");
            Label caption=label(title);
            caption.addCssClass("dim-label");
            widget.append(count);
            widget.append(caption);
        }
        public Box widget(){return widget;}
        public void set(long value){count.setText(Long.toString(value));}
    }

    public static final class Detail {
        private final Box widget=new Box(Orientation.HORIZONTAL,12);
        private final Label amount=label("—");
        public Detail(String title) {
            Label caption=label(title);
            caption.addCssClass("dim-label");
            caption.setHexpand(true);
            amount.setHalign(Align.END);
            widget.append(caption);
            widget.append(amount);
        }
        public Box widget(){return widget;}
        public void set(String value){amount.setText(value);}
    }

    public static final class Usage {
        private final Box widget=new Box(Orientation.VERTICAL,6);
        private final Detail amount;
        private final ProgressBar bar=new ProgressBar();
        private final Label percent=label("—");
        private final GtkMotion.Progress motion=new GtkMotion.Progress(bar);
        private final boolean warnAtLimit;
        public Usage(String title,boolean warnAtLimit) {
            this.warnAtLimit=warnAtLimit;
            amount=new Detail(title);
            widget.append(amount.widget());
            bar.addCssClass("spark-usage");
            bar.setHexpand(true);
            widget.append(bar);
            percent.addCssClass("dim-label");
            widget.append(percent);
        }
        public Box widget(){return widget;}
        public void set(long used,long limit) {
            amount.set(SettingsForm.size(used)+" / "+SettingsForm.size(limit));
            double ratio=limit>0?Math.max(0,used/(double)limit):0;
            bar.removeCssClass("error");
            bar.removeCssClass("warning");
            if(warnAtLimit&&ratio>=0.95)bar.addCssClass("error");
            else if(warnAtLimit&&ratio>=0.8)bar.addCssClass("warning");
            motion.set(Math.min(1,ratio));
            percent.setText(limit>0?String.format(Locale.ROOT,"%.1f%% used",ratio*100):
                    used>0?"No capacity; existing data remains":"No capacity");
        }
    }
}
