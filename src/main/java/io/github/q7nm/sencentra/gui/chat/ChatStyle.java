package io.github.q7nm.sencentra.gui.chat;

import org.gnome.gtk.CssProvider;
import org.gnome.gtk.Gtk;
import org.gnome.gtk.Window;

final class ChatStyle {

    private static CssProvider styles;

    private ChatStyle() {
    }

    static void install(Window window) {
        if (styles != null)
            return;
        styles = new CssProvider();
        styles.loadFromString("""
                        .sencentra-compact .sencentra-touch-target {
                            min-height: 30px;
                            min-width: 30px;
                            padding: 3px 5px;
                        }
                        .sencentra-message .sencentra-message-actions {
                            min-height: 20px;
                            min-width: 24px;
                            padding: 0;
                        }
                        .sencentra-message-menu button {
                            min-height: 28px;
                            padding: 3px 8px;
                        }
                        .sencentra-chat-header {
                            padding: 5px 8px;
                        }
                        .sencentra-chat-search-header {
                            padding: 12px 10px;
                            min-height: 44px;
                        }
                        .sencentra-chat-sidebar .sencentra-sidebar-row, .sencentra-chat-search .sencentra-sidebar-row {
                            padding: 5px 8px;
                            min-height: 40px;
                        }
                        .sencentra-chat-history {
                            background-color: alpha(currentColor, 0.035);
                        }
                        .sencentra-history-list, .sencentra-history-list > row {
                            background-color: transparent;
                            padding: 0;
                            margin: 0;
                            min-height: 0;
                            box-shadow: none;
                            border: none;
                        }
                        .sencentra-message {
                            padding: 5px 9px;
                            border-radius: 14px;
                            background-color: alpha(currentColor, 0.075);
                        }
                        .sencentra-message.sencentra-outgoing {
                            background-color: alpha(@accent_bg_color, 0.22);
                        }
                        .sencentra-message.sencentra-outgoing.sencentra-grouped {
                            border-top-right-radius: 5px;
                        }
                        .sencentra-message.sencentra-incoming.sencentra-grouped {
                            border-top-left-radius: 5px;
                        }
                        .sencentra-message.sencentra-highlight {
                            box-shadow: inset 0 0 0 2px @accent_bg_color;
                        }
                        .sencentra-unread-divider {
                            background-color: alpha(@accent_bg_color,0.17);
                            color: @accent_color;
                            font-weight: 600;
                            padding: 5px 10px;
                            border-radius: 8px;
                            font-size: 0.85em;
                        }
                        .sencentra-chat-drop:drop(active) {
                            box-shadow: inset 0 0 0 2px @accent_bg_color;
                            border-radius: 10px;
                        }
                        .sencentra-message-quote, .sencentra-composer-context {
                            border-left: 3px solid @accent_bg_color;
                            background-color: alpha(currentColor, 0.05);
                        }
                        .sencentra-message-quote {
                            border-radius: 5px;
                            padding: 5px 8px;
                        }
                        .sencentra-chat-date {
                            background-color: alpha(currentColor, 0.075);
                            border-radius: 12px;
                            padding: 4px 10px;
                            font-size: 0.85em;
                        }
                        .sencentra-composer {
                            padding: 3px 0;
                        }
                        .sencentra-composer-input {
                            background-color: alpha(currentColor,0.065);
                            border-radius: 17px;
                        }
                        .sencentra-composer-text, .sencentra-composer-text text {
                            background-color: transparent;
                        }
                        .sencentra-composer-context {
                            border-radius: 8px;
                            padding: 4px 8px;
                        }
                        .sencentra-attachment-summary {
                            padding: 12px;
                        }
                        .sencentra-file-card {
                            padding: 8px 10px;
                        }
                        .sencentra-file-symbol {
                            background-color: alpha(@accent_bg_color,0.23);
                            border-radius: 22px;
                            padding: 5px;
                        }
                        .sencentra-photo-card {
                            padding: 3px;
                        }
                        .sencentra-photo-card picture {
                            border-radius: 8px;
                        }
                        .sencentra-viewer-header {
                            padding: 10px 14px;
                        }
                        .sencentra-viewer-stage, .sencentra-viewer-stage viewport, .sencentra-viewer-stage scrolledwindow,
                        .sencentra-viewer-stage picture {
                            background-color: transparent;
                            background-image: none;
                            box-shadow: none;
                            border: none;
                        }
                        .sencentra-viewer-footer {
                            padding: 8px 14px;
                        }
                        .sencentra-viewer-mode.sencentra-selected {
                            background-color: alpha(@accent_bg_color,0.24);
                        }
                        """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(), styles, 600);
    }
}
