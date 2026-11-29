package io.github.q7nm.spark.gui.settings.widgets;

import org.gnome.gtk.*;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.scroll;

public final class SettingsLayout {
    private static CssProvider styles;
    private SettingsLayout() {}

    public static Box create(Window window,Box navigation,Box body,Box outer,ScrolledWindow contentScroll) {
        installStyle(window);
        Box shell=new Box(Orientation.HORIZONTAL,0);
        shell.addCssClass("spark-settings");
        navigation.setMarginTop(12);
        navigation.setMarginBottom(12);
        navigation.setMarginStart(10);
        navigation.setMarginEnd(10);
        var navScroll=scroll(navigation);
        navScroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        navScroll.setMinContentWidth(228);
        navScroll.setSizeRequest(228,-1);
        navScroll.setHexpand(false);
        navScroll.addCssClass("spark-settings-sidebar");
        shell.append(navScroll);
        shell.append(new Separator(Orientation.VERTICAL));

        contentScroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        contentScroll.setMinContentWidth(480);
        contentScroll.setHexpand(true);
        outer.setHexpand(true);
        body.setMarginTop(24);
        body.setMarginBottom(24);
        body.setMarginStart(24);
        body.setMarginEnd(30);
        body.setSizeRequest(420,-1);
        body.setHalign(Align.CENTER);
        shell.append(outer);
        window.setSizeRequest(760,440);
        return shell;
    }

    private static void installStyle(Window window) {
        if(styles!=null)return;
        styles=new CssProvider();
        styles.loadFromData("""
                .spark-settings-sidebar {
                    background-color: alpha(currentColor, 0.045);
                }
                .spark-settings .spark-settings-nav {
                    border: none;
                    border-radius: 8px;
                    padding: 9px 12px;
                    min-height: 24px;
                    box-shadow: none;
                    background-image: none;
                }
                .spark-settings .spark-settings-nav.spark-selected {
                    background-color: alpha(currentColor, 0.13);
                }
                .spark-settings .spark-settings-card {
                    background-color: alpha(currentColor, 0.055);
                    border: 1px solid alpha(currentColor, 0.10);
                    border-radius: 12px;
                    padding: 0;
                }
                .spark-settings .spark-settings-card separator {
                    background-color: alpha(currentColor, 0.09);
                    min-height: 1px;
                }
                """,-1);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(),styles,600);
    }
}
