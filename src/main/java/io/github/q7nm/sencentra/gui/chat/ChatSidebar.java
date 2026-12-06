package io.github.q7nm.sencentra.gui.chat;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.CssProvider;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Gtk;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.Separator;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import org.gnome.gtk.Window;

import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.ConnectionRoute;
import io.github.q7nm.sencentra.gui.widgets.GtkMotion;
import io.github.q7nm.sencentra.gui.widgets.GtkWidgets;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;

final class ChatSidebar {

    record Row(String peerId, String label, String detail, long unread, boolean pinned, long timestamp,
            boolean connected, byte[] avatar, String draft) {

        Row(String peerId, String label, String detail) {
            this(peerId, label, detail, 0, false, 0, false, null, null);
        }

        Row(String peerId, String label, String detail, long unread, boolean pinned, long timestamp, boolean connected,
                byte[] avatar) {
            this(peerId, label, detail, unread, pinned, timestamp, connected, avatar, null);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Row value && Objects.equals(peerId, value.peerId)
                    && Objects.equals(label, value.label) && Objects.equals(detail, value.detail)
                    && unread == value.unread && pinned == value.pinned && timestamp == value.timestamp
                    && connected == value.connected && Arrays.equals(avatar, value.avatar)
                    && Objects.equals(draft, value.draft);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(peerId, label, detail, unread, pinned, timestamp, connected, draft)
                    + Arrays.hashCode(avatar);
        }
    }

    private static CssProvider styles;
    private final Box root = new Box(Orientation.VERTICAL, 0);
    private final Stack pages = new Stack(), headers = new Stack(), sections = new Stack();
    private final Button history = new Button();
    private final Map<String, SidebarList> lists = new LinkedHashMap<>();
    private final Label archiveUnread = new Label("");
    private final Revealer archiveUnreadReveal = new Revealer();
    private final Button back = new Button();
    private final Label self = new Label("");
    private final Label connection = new Label("");
    private final AvatarView selfPicture = new AvatarView(44);
    private String currentMode = "";
    private boolean actionsEnabled = true;
    final Entry search = new Entry();
    final Button chats = new Button(), contacts = new Button(), archive = new Button(), addContact = new Button();

    Box widget() {
        return root;
    }

    void build(Window window, String profile, Runnable openProfile, Runnable searchHistory, Runnable quit,
            Runnable backToChats, GlobalSearchPage global) {
        installStyle(window);
        root.addCssClass("sencentra-chat-sidebar");
        root.setSizeRequest(244, -1);
        Box top = new Box(Orientation.VERTICAL, 10);
        top.setMarginStart(12);
        top.setMarginEnd(12);
        top.setMarginBottom(8);
        Box normal = new Box(Orientation.VERTICAL, 0);
        normal.setVexpand(true);
        Box header = new Box(Orientation.HORIZONTAL, 6);
        Label brand = new Label("Sencentra");
        brand.addCssClass("title-1");
        brand.setHalign(Align.START);
        brand.setHexpand(true);
        header.append(brand);
        iconButton(addContact, SencentraIcons.Kind.PLUS, "Add contact");
        header.append(addContact);
        iconButton(history, SencentraIcons.Kind.SEARCH, "Global search");
        history.onClicked(searchHistory::run);
        header.append(history);
        headers.setHhomogeneous(true);
        headers.addNamed(header, "normal");
        headers.addNamed(global.header(), "search");
        headers.setVisibleChildName("normal");
        headers.setMarginStart(12);
        headers.setMarginEnd(12);
        headers.setMarginTop(12);
        headers.setMarginBottom(8);
        root.append(headers);
        Box modes = new Box(Orientation.HORIZONTAL, 4);
        modes.setHomogeneous(true);
        modeButton(chats, "Chats");
        modeButton(contacts, "Contacts");
        modes.append(chats);
        modes.append(contacts);
        top.append(modes);
        search.setPlaceholderText("Search contacts");
        search.setMaxLength(256);
        search.setWidthChars(8);
        search.setMaxWidthChars(18);
        search.setMarginStart(4);
        search.setMarginEnd(4);
        normal.append(top);

        pages.setVexpand(true);
        pages.setHexpand(true);
        for (String mode : List.of("CHATS", "ARCHIVE", "CONTACTS")) {
            SidebarList list = new SidebarList(mode);
            lists.put(mode, list);
            pages.addNamed(list.widget(), mode);
        }
        Objects.requireNonNull(lists.get("CONTACTS")).prepend(search);
        Box archiveRow = new Box(Orientation.HORIZONTAL, 10);
        archiveRow.append(SencentraIcons.create(SencentraIcons.Kind.ARCHIVE));
        Label archiveTitle = new Label("Archived chats");
        archiveTitle.setHalign(Align.START);
        archiveTitle.setHexpand(true);
        archiveRow.append(archiveTitle);
        archiveUnread.addCssClass("sencentra-unread");
        archiveUnreadReveal.setChild(archiveUnread);
        archiveUnreadReveal.setTransitionType(RevealerTransitionType.SLIDE_LEFT);
        archiveRow.append(archiveUnreadReveal);
        archive.setChild(archiveRow);
        archive.addCssClass("sencentra-sidebar-archive");
        UiUpdates.tooltip(archive, "Open archived chats");
        Objects.requireNonNull(lists.get("CHATS")).prepend(archive);
        Box backRow = new Box(Orientation.HORIZONTAL, 10);
        backRow.append(SencentraIcons.create(SencentraIcons.Kind.LEFT));
        Label backTitle = new Label("Archived chats");
        backTitle.setHexpand(true);
        backTitle.setHalign(Align.START);
        backRow.append(backTitle);
        back.setChild(backRow);
        back.addCssClass("sencentra-sidebar-archive");
        UiUpdates.tooltip(back, "Back to chats");
        back.onClicked(backToChats::run);
        Objects.requireNonNull(lists.get("ARCHIVE")).prepend(back);
        normal.append(pages);
        pages.setVisibleChildName("CHATS");

        normal.append(new Separator(Orientation.HORIZONTAL));
        Box footer = new Box(Orientation.VERTICAL, 8);
        inset(footer, 10);
        Box line = new Box(Orientation.HORIZONTAL, 6);
        Button profileButton = new Button();
        profileButton.addCssClass("sencentra-sidebar-action");
        profileButton.setHexpand(true);
        profileButton.setTooltipText("My profile");
        Box profileRow = new Box(Orientation.HORIZONTAL, 8);
        profileRow.append(selfPicture.widget());
        Box labels = new Box(Orientation.VERTICAL, 3);
        labels.setHexpand(true);
        GtkWidgets.compactLabel(self);
        self.addCssClass("heading");
        labels.append(self);
        GtkWidgets.compactLabel(connection);
        connection.addCssClass("dim-label");
        labels.append(connection);
        profileRow.append(labels);
        profileButton.setChild(profileRow);
        profileButton.onClicked(openProfile::run);
        line.append(profileButton);
        Button quitButton = new Button();
        iconButton(quitButton, SencentraIcons.Kind.LOGOUT, "Quit Sencentra");
        quitButton.onClicked(quit::run);
        line.append(quitButton);
        footer.append(line);
        normal.append(footer);
        sections.setVexpand(true);
        sections.setHexpand(true);
        sections.addNamed(normal, "normal");
        sections.addNamed(global.widget(), "search");
        sections.setVisibleChildName("normal");
        root.append(sections);
        profile(profile, null);
    }

    void showSearch(boolean open) {
        String name = open ? "search" : "normal";
        if (name.equals(sections.getVisibleChildName()))
            return;
        headers.setVisibleChildFull(name, StackTransitionType.CROSSFADE);
        GtkMotion.slide(sections, name, open);
        if (!open)
            history.grabFocus();
    }

    private static void inset(Box box, int value) {
        box.setMarginStart(value);
        box.setMarginEnd(value);
        box.setMarginTop(value);
        box.setMarginBottom(value);
    }

    private static void iconButton(Button button, SencentraIcons.Kind kind, String tooltip) {
        button.setChild(SencentraIcons.create(kind));
        button.setTooltipText(tooltip);
        button.addCssClass("sencentra-sidebar-action");
        button.setValign(Align.CENTER);
    }

    private static void modeButton(Button button, String title) {
        button.setLabel(title);
        button.addCssClass("sencentra-sidebar-mode");
    }

    void mode(String mode, boolean changed) {
        currentMode = mode;
        selectedClass(chats, "CHATS".equals(mode) || "ARCHIVE".equals(mode));
        selectedClass(contacts, "CONTACTS".equals(mode));
        if (changed) {
            for (SidebarList list : lists.values())
                list.setActionsEnabled(false);
        }
        setActionsEnabled(actionsEnabled, mode);
    }

    void setActionsEnabled(boolean enabled, String mode) {
        actionsEnabled = enabled;
        UiUpdates.sensitive(addContact, enabled);
        UiUpdates.sensitive(chats, enabled);
        UiUpdates.sensitive(contacts, enabled);
        UiUpdates.sensitive(archive, enabled && "CHATS".equals(mode));
        UiUpdates.sensitive(back, enabled && "ARCHIVE".equals(mode));
        for (var item : lists.entrySet())
            item.getValue().setActionsEnabled(enabled && item.getKey().equals(mode));
    }

    void archiveUnread(long unread) {
        if (unread > 0)
            UiUpdates.text(archiveUnread, unread > 999 ? "999+" : Long.toString(unread));
        UiUpdates.reveal(archiveUnreadReveal, unread > 0);
    }

    void profile(String name, byte[] avatar) {
        UiUpdates.text(self, name == null || name.isBlank() ? "Local profile" : name);
        selfPicture.setImage(avatar);
    }

    void connection(int count, int port) {
        UiUpdates.text(connection, count == 0 ? "No direct peers" : count + " connected");
        UiUpdates.tooltip(connection, count + " directly connected peers · TCP " + port);
    }

    boolean canReturnFromArchive() {
        return "ARCHIVE".equals(currentMode) && "normal".equals(sections.getVisibleChildName())
                && "ARCHIVE".equals(pages.getVisibleChildName()) && back.getMapped() && back.isSensitive();
    }

    boolean nearBottom() {
        SidebarList list = lists.get(currentMode);
        return "normal".equals(sections.getVisibleChildName()) && list != null && list.nearBottom();
    }

    void onScroll(Runnable callback) {
        for (SidebarList list : lists.values())
            list.onScroll(callback);
    }

    void select(String peer) {
        for (SidebarList list : lists.values())
            list.select(peer);
    }

    void render(List<Row> data, String mode, String selected, boolean reset, Consumer<Row> action) {
        if (!mode.equals(currentMode))
            return;
        SidebarList list = Objects.requireNonNull(lists.get(mode));
        list.render(data, selected, action, actionsEnabled, !reset);
        if (reset)
            list.resetScroll();
        String previous = pages.getVisibleChildName();
        if (!mode.equals(previous)) {
            List<String> order = List.of("CHATS", "ARCHIVE", "CONTACTS");
            GtkMotion.slide(pages, mode, order.indexOf(mode) > order.indexOf(previous));
        }
    }

    void updateConnections(Map<String, ConnectionRoute> states) {
        SidebarList list = lists.get(currentMode);
        if (list != null)
            list.updateConnections(states);
    }

    void updateTyping(Set<String> peers) {
        for (SidebarList list : lists.values())
            list.updateTyping(peers);
    }

    private static void selectedClass(Button button, boolean selected) {
        UiUpdates.css(button, "sencentra-selected", selected);
    }

    private static void installStyle(Window window) {
        if (styles != null)
            return;
        styles = new CssProvider();
        styles.loadFromString("""
                        .sencentra-chat-sidebar {
                            background-color: alpha(currentColor, 0.045);
                        }
                        .sencentra-chat-sidebar .sencentra-sidebar-mode,
                        .sencentra-chat-sidebar .sencentra-sidebar-action,
                        .sencentra-chat-sidebar .sencentra-sidebar-archive,
                        .sencentra-chat-sidebar .sencentra-sidebar-row {
                            border: none;
                            box-shadow: none;
                            background-image: none;
                            background-color: transparent;
                            border-radius: 9px;
                        }
                        .sencentra-chat-sidebar .sencentra-sidebar-row {
                            padding: 9px 10px;
                            min-height: 48px;
                        }
                        .sencentra-chat-sidebar .sencentra-sidebar-archive {
                            padding: 8px 10px;
                            min-height: 24px;
                        }
                        .sencentra-chat-sidebar .sencentra-sidebar-mode {
                            padding: 7px 4px;
                        }
                        .sencentra-chat-sidebar .sencentra-sidebar-action {
                            padding: 6px;
                        }
                        .sencentra-chat-sidebar .sencentra-sidebar-mode:hover,
                        .sencentra-chat-sidebar .sencentra-sidebar-action:hover,
                        .sencentra-chat-sidebar .sencentra-sidebar-archive:hover,
                        .sencentra-chat-sidebar .sencentra-sidebar-row:hover {
                            background-color: alpha(currentColor, 0.075);
                        }
                        .sencentra-chat-sidebar .sencentra-sidebar-action:active,
                        .sencentra-chat-sidebar .sencentra-sidebar-row:active,
                        .sencentra-chat-sidebar .sencentra-sidebar-archive:active {
                            background-color: alpha(currentColor, 0.19);
                        }
                        .sencentra-chat-sidebar .sencentra-selected {
                            background-color: alpha(currentColor, 0.15);
                        }
                        .sencentra-chat-sidebar .sencentra-unread {
                            background-color: #4879c5;
                            color: white;
                            border-radius: 10px;
                            padding: 2px 7px;
                            font-size: 0.86em;
                            font-weight: bold;
                        }
                        .sencentra-chat-sidebar entry {
                            border-radius: 8px;
                            padding: 5px 8px;
                        }
                        """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(), styles, 600);
    }
}
