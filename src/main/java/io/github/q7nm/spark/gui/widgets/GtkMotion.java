package io.github.q7nm.spark.gui.widgets;

import org.gnome.glib.GLib;
import org.gnome.gtk.ProgressBar;
import org.gnome.gtk.Widget;
import java.util.WeakHashMap;

public final class GtkMotion {
    private static final WeakHashMap<Widget,Long> fades=new WeakHashMap<>();
    private GtkMotion() {}

    private static boolean enabled(Widget widget) {
        try {
            return Boolean.TRUE.equals(widget.getSettings().getProperty("gtk-enable-animations"));
        } catch(RuntimeException error) {
            return false;
        }
    }

    private static double ease(double t){return 1-Math.pow(1-Math.min(1,Math.max(0,t)),3);}

    public static void fadeIn(Widget widget,int durationMillis) {
        if(widget.getRoot()==null)return;
        if(!enabled(widget)){fades.remove(widget);widget.setOpacity(1);return;}
        long start=System.nanoTime();
        fades.put(widget,start);
        widget.setOpacity(0.35);
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT,16,()->{
            if(!Long.valueOf(start).equals(fades.get(widget)))return false;
            if(widget.getRoot()==null||!enabled(widget)){fades.remove(widget);widget.setOpacity(1);return false;}
            double t=(System.nanoTime()-start)/(durationMillis*1_000_000.0);
            widget.setOpacity(0.35+0.65*ease(t));
            if(t>=1){fades.remove(widget);return false;}
            return true;
        });
    }

    public static final class Progress {
        private final ProgressBar bar;
        private double target;
        private double from;
        private long started;
        private boolean running;
        public Progress(ProgressBar bar){this.bar=bar;}
        public void set(double value) {
            double next=Math.max(0,Math.min(1,value));
            if(!Double.isFinite(next))return;
            if(Double.compare(target,next)==0)return;
            target=next;
            if(bar.getRoot()==null||!bar.getMapped()||!enabled(bar)) {
                bar.setFraction(target);
                return;
            }
            from=bar.getFraction();
            started=System.nanoTime();
            if(running)return;
            running=true;
            GLib.timeoutAdd(GLib.PRIORITY_DEFAULT,16,()->{
                if(bar.getRoot()==null||!bar.getMapped()||!enabled(bar)) {
                    running=false;
                    bar.setFraction(target);
                    return false;
                }
                double t=(System.nanoTime()-started)/240_000_000.0;
                bar.setFraction(from+(target-from)*ease(t));
                if(t>=1){running=false;return false;}
                return true;
            });
        }
    }
}
