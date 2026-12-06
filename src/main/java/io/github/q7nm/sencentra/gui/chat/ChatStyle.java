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
                        .sencentra-chat-header {
                            padding: 8px 10px;
                        }
                        .sencentra-chat-search-header {
                            padding: 12px 10px;
                            min-height: 44px;
                        }
                        .sencentra-chat-search .sencentra-sidebar-row, .sencentra-chat-search-header .sencentra-sidebar-action {
                            border: none;
                            box-shadow: none;
                            background-image: none;
                            background-color: transparent;
                            border-radius: 9px;
                        }
                        .sencentra-chat-search .sencentra-sidebar-row {
                            padding: 9px 10px;
                            min-height: 48px;
                        }
                        .sencentra-chat-search-header .sencentra-sidebar-action {
                            padding: 6px;
                        }
                        .sencentra-chat-search .sencentra-sidebar-row:hover, .sencentra-chat-search-header .sencentra-sidebar-action:hover {
                            background-color: alpha(currentColor,0.075);
                        }
                        .sencentra-chat-search .sencentra-sidebar-row:active {
                            background-color: alpha(currentColor,0.19);
                        }
                        .sencentra-chat-settings .sencentra-chat-setting-action {
                            padding: 7px 8px;
                        }
                        .sencentra-chat-settings .sencentra-chat-setting-action:hover {
                            background-color: alpha(currentColor,0.075);
                        }
                        .sencentra-chat-settings .sencentra-chat-setting-action.destructive-action {
                            color: #d34b4b;
                        }
                        .sencentra-chat-action, .sencentra-message-menu button {
                            border: none;
                            box-shadow: none;
                            background-image: none;
                            background-color: transparent;
                            border-radius: 9px;
                        }
                        .sencentra-chat-action {
                            padding: 6px 8px;
                        }
                        .sencentra-chat-action:hover, .sencentra-message-menu button:hover {
                            background-color: alpha(currentColor, 0.075);
                        }
                        .sencentra-chat-action:active, .sencentra-message-menu button:active {
                            background-color: alpha(currentColor, 0.15);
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
                            padding: 9px 12px;
                            border-radius: 14px;
                            background-color: alpha(currentColor, 0.075);
                        }
                        .sencentra-message.sencentra-outgoing {
                            background-color: alpha(#4879c5, 0.22);
                        }
                        .sencentra-message.sencentra-outgoing.sencentra-grouped {
                            border-top-right-radius: 5px;
                        }
                        .sencentra-message.sencentra-incoming.sencentra-grouped {
                            border-top-left-radius: 5px;
                        }
                        .sencentra-message.sencentra-highlight {
                            box-shadow: inset 0 0 0 2px #4879c5;
                        }
                        .sencentra-message-text selection, .sencentra-message-text:backdrop selection {
                            background-color: #4879c5;
                            color: #ffffff;
                        }
                        .sencentra-message-meta {
                            font-size: 0.85em;
                        }
                        .sencentra-unread-divider {
                            background-color: alpha(#4879c5,0.17);
                            color: #398de5;
                            font-weight: 600;
                            padding: 5px 10px;
                            border-radius: 8px;
                            font-size: 0.85em;
                        }
                        .sencentra-chat-drop:drop(active) {
                            box-shadow: inset 0 0 0 2px #4879c5;
                            border-radius: 10px;
                        }
                        .sencentra-message-quote {
                            border-left: 3px solid #4879c5;
                            border-radius: 5px;
                            padding: 5px 8px;
                            background-color: alpha(currentColor, 0.05);
                        }
                        .sencentra-chat-date {
                            background-color: alpha(currentColor, 0.075);
                            border-radius: 12px;
                            padding: 4px 10px;
                            font-size: 0.85em;
                        }
                        .sencentra-message-menu button {
                            padding: 7px 10px;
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
                            border-left: 3px solid #4879c5;
                            border-radius: 8px;
                            background-color: alpha(currentColor,0.05);
                            padding: 4px 8px;
                        }
                        .sencentra-composer-send {
                            border: none;
                            box-shadow: none;
                            background-image: none;
                            background-color: #4879c5;
                            border-radius: 22px;
                            padding: 8px;
                        }
                        .sencentra-composer-send:hover {
                            background-color: #398de5;
                        }
                        .sencentra-composer-send:disabled {
                            background-color: alpha(currentColor,0.18);
                            opacity: 0.6;
                        }
                        .sencentra-attachment-summary {
                            background-color: alpha(currentColor,0.065);
                            border-radius: 12px;
                            padding: 12px;
                        }
                        .sencentra-file-card {
                            border: none;
                            box-shadow: none;
                            background-image: none;
                            background-color: alpha(currentColor,0.055);
                            border-radius: 11px;
                            padding: 8px 10px;
                        }
                        .sencentra-file-card:hover {
                            background-color: alpha(currentColor,0.10);
                        }
                        .sencentra-file-card:active {
                            background-color: alpha(currentColor,0.16);
                        }
                        .sencentra-file-symbol {
                            background-color: alpha(#4879c5,0.23);
                            border-radius: 22px;
                            padding: 5px;
                        }
                        .sencentra-file-name {
                            font-weight: 600;
                        }
                        .sencentra-photo-card {
                            border: none;
                            box-shadow: none;
                            background-image: none;
                            background-color: alpha(currentColor,0.055);
                            border-radius: 10px;
                            padding: 3px;
                        }
                        .sencentra-photo-card:hover {
                            background-color: alpha(currentColor,0.12);
                        }
                        .sencentra-photo-card picture {
                            border-radius: 8px;
                        }
                        .sencentra-image-viewer {
                            background-color: transparent;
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
                        .sencentra-viewer-mode {
                            border-radius: 9px;
                            padding: 6px 12px;
                        }
                        .sencentra-viewer-mode.sencentra-selected {
                            background-color: alpha(#4879c5,0.24);
                        }
                        .sencentra-chat-latest {
                            border-radius: 24px;
                            padding: 8px;
                        }
                        """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(), styles, 600);
    }
}
