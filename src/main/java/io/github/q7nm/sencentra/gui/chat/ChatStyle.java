package io.github.q7nm.sencentra.gui.chat;

import org.gnome.gtk.*;

final class ChatStyle {
    private static CssProvider styles;
    private ChatStyle(){}

    static void install(Window window){
        if(styles!=null)return;
        styles=new CssProvider();
        styles.loadFromString("""
                .spark-chat-header { padding: 8px 10px; }
                .spark-chat-search-header { padding: 12px 10px; min-height: 44px; }
                .spark-chat-search .spark-sidebar-row, .spark-chat-search-header .spark-sidebar-action {
                    border: none; box-shadow: none; background-image: none; background-color: transparent;
                    border-radius: 9px; transition: background-color 160ms ease-out;
                }
                .spark-chat-search .spark-sidebar-row { padding: 9px 10px; min-height: 48px; }
                .spark-chat-search-header .spark-sidebar-action { padding: 6px; }
                .spark-chat-search .spark-sidebar-row:hover, .spark-chat-search-header .spark-sidebar-action:hover {
                    background-color: alpha(currentColor,0.075);
                }
                .spark-chat-search .spark-sidebar-row:active { background-color: alpha(currentColor,0.19); }
                .spark-chat-settings .spark-chat-setting-action { padding: 7px 8px; }
                .spark-chat-settings .spark-chat-setting-action:hover { background-color: alpha(currentColor,0.075); }
                .spark-chat-settings .spark-chat-setting-action.destructive-action { color: #d34b4b; }
                .spark-chat-action, .spark-message-menu button {
                    border: none; box-shadow: none; background-image: none;
                    background-color: transparent; border-radius: 9px;
                    transition: background-color 160ms ease-out;
                }
                .spark-chat-action { padding: 6px 8px; }
                .spark-chat-action:hover, .spark-message-menu button:hover {
                    background-color: alpha(currentColor, 0.075);
                }
                .spark-chat-action:active, .spark-message-menu button:active {
                    background-color: alpha(currentColor, 0.15);
                }
                .spark-chat-history { background-color: alpha(currentColor, 0.035); }
                .spark-history-list, .spark-history-list > row {
                    background-color: transparent; padding: 0; margin: 0; min-height: 0;
                    box-shadow: none; border: none;
                }
                .spark-message {
                    padding: 9px 12px; border-radius: 14px;
                    background-color: alpha(currentColor, 0.075);
                    transition: background-color 160ms ease-out, box-shadow 160ms ease-out;
                }
                .spark-message.spark-outgoing { background-color: alpha(#4879c5, 0.22); }
                .spark-message.spark-outgoing.spark-grouped { border-top-right-radius: 5px; }
                .spark-message.spark-incoming.spark-grouped { border-top-left-radius: 5px; }
                .spark-message.spark-highlight { box-shadow: inset 0 0 0 2px #4879c5; }
                .spark-message-text selection, .spark-message-text:backdrop selection {
                    background-color: #4879c5; color: #ffffff;
                }
                .spark-message-meta { font-size: 0.85em; }
                .spark-unread-divider {
                    background-color: alpha(#4879c5,0.17); color: #398de5;
                    font-weight: 600; padding: 5px 10px; border-radius: 8px;
                    font-size: 0.85em;
                }
                .spark-chat-drop:drop(active) { box-shadow: inset 0 0 0 2px #4879c5; border-radius: 10px; }
                .spark-message-quote {
                    border-left: 3px solid #4879c5; border-radius: 5px;
                    padding: 5px 8px; background-color: alpha(currentColor, 0.05);
                }
                .spark-chat-date {
                    background-color: alpha(currentColor, 0.075);
                    border-radius: 12px; padding: 4px 10px; font-size: 0.85em;
                }
                .spark-message-menu button { padding: 7px 10px; }
                .spark-composer { padding: 3px 0; }
                .spark-composer-input { background-color: alpha(currentColor,0.065); border-radius: 17px; }
                .spark-composer-text, .spark-composer-text text { background-color: transparent; }
                .spark-composer-context {
                    border-left: 3px solid #4879c5; border-radius: 8px;
                    background-color: alpha(currentColor,0.05); padding: 4px 8px;
                }
                .spark-composer-send {
                    border: none; box-shadow: none; background-image: none; background-color: #4879c5;
                    border-radius: 22px; padding: 8px;
                    transition: background-color 160ms ease-out, opacity 160ms ease-out;
                }
                .spark-composer-send:hover { background-color: #398de5; }
                .spark-composer-send:disabled { background-color: alpha(currentColor,0.18); opacity: 0.6; }
                .spark-attachment-summary { background-color: alpha(currentColor,0.065); border-radius: 12px; padding: 12px; }
                .spark-file-card {
                    border: none; box-shadow: none; background-image: none;
                    background-color: alpha(currentColor,0.055);
                    border-radius: 11px; padding: 8px 10px;
                    transition: background-color 160ms ease-out;
                }
                .spark-file-card:hover { background-color: alpha(currentColor,0.10); }
                .spark-file-card:active { background-color: alpha(currentColor,0.16); }
                .spark-file-symbol {
                    background-color: alpha(#4879c5,0.23);
                    border-radius: 22px; padding: 5px;
                }
                .spark-file-name { font-weight: 600; }
                .spark-photo-card {
                    border: none; box-shadow: none; background-image: none;
                    background-color: alpha(currentColor,0.055);
                    border-radius: 10px; padding: 3px;
                    transition: background-color 160ms ease-out;
                }
                .spark-photo-card:hover { background-color: alpha(currentColor,0.12); }
                .spark-photo-card picture { border-radius: 8px; }
                .spark-image-viewer { background-color: transparent; }
                .spark-viewer-header { padding: 10px 14px; }
                .spark-viewer-stage, .spark-viewer-stage viewport, .spark-viewer-stage scrolledwindow,
                .spark-viewer-stage picture { background-color: transparent; background-image: none; box-shadow: none; border: none; }
                .spark-viewer-footer { padding: 8px 14px; }
                .spark-viewer-mode { border-radius: 9px; padding: 6px 12px; }
                .spark-viewer-mode.spark-selected { background-color: alpha(#4879c5,0.24); }
                .spark-chat-latest {
                    border-radius: 24px; padding: 8px;
                    transition: background-color 160ms ease-out, box-shadow 160ms ease-out;
                }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(),styles,600);
    }
}
