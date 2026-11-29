package io.github.q7nm.spark.gui.settings.widgets;

import org.gnome.gtk.*;
import java.util.Locale;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.label;

public final class SettingsMetrics {
    private SettingsMetrics() {}

    public static Box metric(String title,long value) {
        Box box=new Box(Orientation.VERTICAL,4);
        box.addCssClass("spark-metric");
        Label count=label(Long.toString(value));
        count.addCssClass("title-2");
        Label caption=label(title);
        caption.addCssClass("dim-label");
        box.append(count);
        box.append(caption);
        return box;
    }

    public static Box detail(String title,String value) {
        Box row=new Box(Orientation.HORIZONTAL,12);
        Label caption=label(title);
        caption.addCssClass("dim-label");
        caption.setHexpand(true);
        Label amount=label(value);
        amount.setHalign(Align.END);
        row.append(caption);
        row.append(amount);
        return row;
    }

    public static Box usage(String title,long used,long limit) {
        return usage(title,used,limit,true);
    }

    public static Box usage(String title,long used,long limit,boolean warnAtLimit) {
        Box box=new Box(Orientation.VERTICAL,6);
        box.append(detail(title,SettingsForm.size(used)+" / "+SettingsForm.size(limit)));
        double ratio=limit>0?Math.max(0,used/(double)limit):0;
        ProgressBar bar=new ProgressBar();
        bar.addCssClass("spark-usage");
        if(warnAtLimit&&ratio>=0.95)bar.addCssClass("error");
        else if(warnAtLimit&&ratio>=0.8)bar.addCssClass("warning");
        bar.setFraction(Math.min(1,ratio));
        bar.setHexpand(true);
        box.append(bar);
        Label percent=label(limit>0?String.format(Locale.ROOT,"%.1f%% used",ratio*100):
                used>0?"No capacity; existing data remains":"No capacity");
        percent.addCssClass("dim-label");
        box.append(percent);
        return box;
    }
}
