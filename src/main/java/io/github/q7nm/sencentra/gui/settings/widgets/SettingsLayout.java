package io.github.q7nm.sencentra.gui.settings.widgets;

import org.gnome.adw.Breakpoint;
import org.gnome.adw.BreakpointCondition;
import org.gnome.adw.HeaderBar;
import org.gnome.adw.NavigationPage;
import org.gnome.adw.NavigationSplitView;
import org.gnome.adw.ToolbarView;
import org.gnome.adw.Window;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.CssProvider;
import org.gnome.gtk.Gtk;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Spinner;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.scroll;

public final class SettingsLayout {
    private static CssProvider styles;

    private SettingsLayout() {
    }

    public static NavigationSplitView create(Window window, Box navigation, Box body, Box outer,
            ScrolledWindow contentScroll) {
        FormFields.install(window);
        installStyle(window);
        var split = new NavigationSplitView();
        split.addCssClass("sencentra-settings");
        split.setMinSidebarWidth(228);
        split.setMaxSidebarWidth(300);
        split.setSidebarWidthFraction(0.25);
        navigation.setMarginTop(12);
        navigation.setMarginBottom(12);
        navigation.setMarginStart(10);
        navigation.setMarginEnd(10);
        var navScroll = scroll(navigation);
        navScroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        navScroll.setMinContentWidth(228);

        var sidebarToolbar = new ToolbarView();
        sidebarToolbar.addTopBar(new HeaderBar());
        sidebarToolbar.setContent(navScroll);
        split.setSidebar(new NavigationPage(sidebarToolbar, "Settings"));

        configurePage(body, contentScroll);
        var contentToolbar = new ToolbarView();
        var header = new HeaderBar();
        var progress = new Spinner();
        header.packStart(progress);
        contentToolbar.addTopBar(header);
        contentToolbar.setContent(outer);
        var contentPage = new NavigationPage(contentToolbar, "Settings");
        split.setContent(contentPage);
        navigation.onNotify("sensitive", ignored -> {
            boolean ready = navigation.getSensitive();
            contentPage.setCanPop(ready);
            progress.setSpinning(!ready);
        });

        var narrow = new Breakpoint(BreakpointCondition.parse("max-width: 760sp"));
        narrow.onApply(() -> split.setCollapsed(true));
        narrow.onUnapply(() -> split.setCollapsed(false));
        window.addBreakpoint(narrow);
        window.setSizeRequest(480, 440);
        return split;
    }

    public static void configurePage(Box body, ScrolledWindow contentScroll) {
        contentScroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        contentScroll.setMinContentWidth(480);
        contentScroll.setHexpand(true);
        body.setMarginTop(24);
        body.setMarginBottom(24);
        body.setMarginStart(24);
        body.setMarginEnd(30);
        body.setSizeRequest(420, -1);
        body.setHalign(Align.FILL);
        body.setHexpand(true);
        body.addCssClass("sencentra-settings-page");
        contentScroll.setPropagateNaturalWidth(false);
    }

    private static void installStyle(Window window) {
        if (styles != null)
            return;
        styles = new CssProvider();
        styles.loadFromString("""
                .sencentra-settings .sencentra-settings-nav {
                    border: none;
                    border-radius: 8px;
                    padding: 9px 12px;
                    min-height: 24px;
                    box-shadow: none;
                    background-image: none;
                    transition: background-color 160ms ease-out;
                }
                .sencentra-settings .sencentra-settings-nav:hover {
                    background-color: alpha(currentColor, 0.075);
                }
                .sencentra-settings .sencentra-settings-nav.sencentra-selected {
                    background-color: alpha(currentColor, 0.13);
                }
                .sencentra-settings .sencentra-settings-custom {
                    padding: 12px 16px;
                }
                .sencentra-settings .sencentra-metric {
                    padding: 4px 8px;
                }
                .sencentra-settings .sencentra-usage progress {
                    min-width: 0;
                    transition: background-color 200ms ease-out;
                    min-height: 8px;
                    border-radius: 5px;
                }
                .sencentra-settings .sencentra-usage trough {
                    min-height: 8px;
                    border-radius: 5px;
                }
                .sencentra-settings .sencentra-usage.warning progress {
                    background-color: #c58a27;
                }
                .sencentra-settings .sencentra-usage.error progress {
                    background-color: #d34b4b;
                }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(), styles, 600);
    }
}
