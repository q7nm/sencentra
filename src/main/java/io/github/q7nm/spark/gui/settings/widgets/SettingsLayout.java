package io.github.q7nm.spark.gui.settings.widgets;

import org.gnome.gtk.*;
import io.github.q7nm.spark.gui.widgets.FormFields;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.scroll;

public final class SettingsLayout {
    private static CssProvider styles;
    private SettingsLayout() {}

    public static Box create(Window window,Box navigation,Box body,Box outer,ScrolledWindow contentScroll) {
        FormFields.install(window);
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

        configurePage(body,contentScroll);
        outer.setHexpand(true);
        shell.append(outer);
        window.setSizeRequest(760,440);
        return shell;
    }

    public static void configurePage(Box body,ScrolledWindow contentScroll){
        contentScroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        contentScroll.setMinContentWidth(480);
        contentScroll.setHexpand(true);
        body.setMarginTop(24);
        body.setMarginBottom(24);
        body.setMarginStart(24);
        body.setMarginEnd(30);
        body.setSizeRequest(420,-1);
        body.setHalign(Align.FILL);
        body.setHexpand(true);
        body.addCssClass("spark-settings-page");
        contentScroll.setPropagateNaturalWidth(false);
    }

    private static void installStyle(Window window) {
        if(styles!=null)return;
        styles=new CssProvider();
        styles.loadFromString("""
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
                    transition: background-color 160ms ease-out;
                }
                .spark-settings .spark-settings-nav:hover {
                    background-color: alpha(currentColor, 0.075);
                }
                .spark-settings .spark-settings-nav.spark-selected {
                    background-color: alpha(currentColor, 0.13);
                }
                .spark-settings .spark-settings-card button,
                .spark-settings .spark-settings-card switch,
                .spark-settings .spark-settings-card switch slider {
                    transition: background-color 160ms ease-out, border-color 160ms ease-out, box-shadow 160ms ease-out;
                }
                .spark-settings .spark-settings-card button.spark-settings-secondary {
                    background-image: none; background-color: alpha(currentColor,0.07);
                    border: 1px solid alpha(currentColor,0.12); border-radius: 9px;
                    box-shadow: none; padding: 7px 10px;
                }
                .spark-settings .spark-settings-card button.spark-settings-secondary:hover {
                    background-color: alpha(currentColor,0.13);
                }
                .spark-settings .spark-metric {
                    padding: 4px 8px;
                }
                .spark-settings .spark-usage progress {
                    min-width: 0;
                    transition: background-color 200ms ease-out;
                    min-height: 8px;
                    border-radius: 5px;
                }
                .spark-settings .spark-usage trough {
                    min-height: 8px;
                    border-radius: 5px;
                }
                .spark-settings .spark-usage.warning progress {
                    background-color: #c58a27;
                }
                .spark-settings .spark-usage.error progress {
                    background-color: #d34b4b;
                }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(),styles,600);
    }
}
