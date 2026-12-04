package io.github.q7nm.sencentra.gui.chat;

import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import io.github.q7nm.sencentra.gui.widgets.ConnectionRoute;

import io.github.q7nm.sencentra.gui.chat.ChatSidebar.Row;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Image;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Overlay;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.Stack;
import org.gnome.pango.EllipsizeMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.function.Consumer;

final class SidebarRow {
    final Button button = new Button();
    private final AvatarView avatar = new AvatarView(44);
    private final Stack connectionDot = new Stack();
    private final boolean contact;
    private boolean typing;
    final Label title = new Label(""), detail = new Label(""), timestamp = new Label(""), unread = new Label("");
    private final Label draftLabel = new Label("Draft:");
    final Image pin = SencentraIcons.create(SencentraIcons.Kind.PIN, 14);
    private final Revealer unreadReveal = new Revealer();
    private Row row;
    private Consumer<Row> action;

    SidebarRow(boolean contact) {
        this.contact = contact;
        button.addCssClass("sencentra-sidebar-row");
        button.setHexpand(true);
        Box content = new Box(Orientation.HORIZONTAL, 10);
        if (contact)
            content.append(avatar.widget());
        else {
            Overlay portrait = new Overlay();
            portrait.setChild(avatar.widget());
            portrait.setHalign(Align.CENTER);
            portrait.setValign(Align.CENTER);
            connectionDot.addNamed(SencentraIcons.create(SencentraIcons.Kind.CONNECTION_DIRECT, 13), "direct");
            connectionDot.addNamed(SencentraIcons.create(SencentraIcons.Kind.CONNECTION_RELAYED, 13), "relayed");
            connectionDot.setSizeRequest(13, 13);
            connectionDot.setHalign(Align.END);
            connectionDot.setValign(Align.END);
            connectionDot.setCanTarget(false);
            connectionDot.setVisible(false);
            portrait.addOverlay(connectionDot);
            portrait.setMeasureOverlay(connectionDot, false);
            content.append(portrait);
        }
        Box labels = new Box(Orientation.VERTICAL, 5);
        labels.setHexpand(true);
        Box upper = new Box(Orientation.HORIZONTAL, 6);
        compact(title);
        title.setHexpand(true);
        title.addCssClass("heading");
        upper.append(title);
        timestamp.addCssClass("dim-label");
        timestamp.addCssClass("caption");
        upper.append(timestamp);
        labels.append(upper);
        Box lower = new Box(Orientation.HORIZONTAL, 5);
        draftLabel.setHalign(Align.START);
        draftLabel.addCssClass("error");
        draftLabel.setVisible(false);
        lower.append(draftLabel);
        compact(detail);
        detail.setHexpand(true);
        detail.addCssClass("dim-label");
        lower.append(detail);
        pin.setValign(Align.CENTER);
        pin.setTooltipText("Pinned chat");
        UiUpdates.visible(pin, false);
        lower.append(pin);
        unread.addCssClass("sencentra-unread");
        unreadReveal.setChild(unread);
        unreadReveal.setTransitionType(RevealerTransitionType.SLIDE_LEFT);
        lower.append(unreadReveal);
        labels.append(lower);
        content.append(labels);
        button.setChild(content);
        button.onClicked(() -> {
            if (row != null && action != null)
                action.accept(row);
        });
    }

    void update(Row value, Consumer<Row> handler) {
        action = handler;
        if (value.equals(row)) {
            UiUpdates.text(timestamp, time(value.timestamp()));
            return;
        }
        row = value;
        UiUpdates.text(title, value.label());
        if (contact)
            UiUpdates.text(detail, value.detail());
        else
            updateDetail();
        UiUpdates.text(timestamp, time(value.timestamp()));
        UiUpdates.visible(timestamp, value.timestamp() > 0);
        UiUpdates.visible(pin, value.pinned());
        if (value.unread() > 0)
            UiUpdates.text(unread, value.unread() > 999 ? "999+" : Long.toString(value.unread()));
        UiUpdates.reveal(unreadReveal, value.unread() > 0);
        UiUpdates.tooltip(button, value.label() + "\n" + value.peerId());
        avatar.setImage(value.avatar());
    }

    void setTyping(boolean active) {
        if (contact || typing == active)
            return;
        typing = active;
        updateDetail();
    }

    private void updateDetail() {
        if (row == null)
            return;
        boolean draft = row.draft() != null;
        UiUpdates.visible(draftLabel, draft);
        UiUpdates.text(detail, draft ? row.draft() : typing ? ConversationActivity.TYPING_LABEL : row.detail());
        UiUpdates.css(detail, "dim-label", draft || !typing);
        UiUpdates.css(detail, "accent", !draft && typing);
    }

    void connection(ConnectionRoute state) {
        if (contact) {
            detail.addCssClass("caption");
            if (state == null)
                ConnectionRoute.applyUnknown(detail, "Checking…");
            else
                state.apply(detail);
        } else {
            boolean connected = state != null && (state.kind() == ConnectionRoute.Kind.DIRECT
                    || state.kind() == ConnectionRoute.Kind.RELAYED);
            if (state != null && connected) {
                String mark = state.kind() == ConnectionRoute.Kind.DIRECT ? "direct" : "relayed";
                if (!mark.equals(connectionDot.getVisibleChildName()))
                    connectionDot.setVisibleChildName(mark);
            }
            UiUpdates.visible(connectionDot, connected);
            if (row != null)
                UiUpdates.tooltip(button, row.label() + "\n" + row.peerId() + "\n" +
                        (state == null ? "Checking…" : state.caption()));
        }
    }

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d");
    private static final DateTimeFormatter YEAR = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private static void compact(Label label) {
        label.setHalign(Align.START);
        label.setEllipsize(EllipsizeMode.END);
        label.setWidthChars(1);
    }

    private static String time(long millis) {
        if (millis <= 0)
            return "";
        var date = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault());
        LocalDate today = LocalDate.now();
        return date.toLocalDate().equals(today) ? CLOCK.format(date)
                : date.getYear() == today.getYear() ? DAY.format(date) : YEAR.format(date);
    }
}
