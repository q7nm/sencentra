package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.CLOCK;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.COPY;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.DELIVERED;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.DELIVERY_ERROR;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.EDIT;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.FORWARD;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.READ;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.REPLY;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.RETRY;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.SENT;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.TRASH;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.lang.foreign.Arena;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

import org.gnome.adw.Dialog;
import org.gnome.adw.HeaderBar;
import org.gnome.adw.ToolbarView;
import org.gnome.gdk.ButtonEvent;
import org.gnome.graphene.Rect;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.EventControllerLegacy;
import org.gnome.gtk.EventSequenceState;
import org.gnome.gtk.GestureClick;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.TextView;
import org.gnome.gtk.Widget;
import org.gnome.gtk.WrapMode;
import org.gnome.pango.EllipsizeMode;
import org.gnome.pango.Pango;
import org.javagi.base.Out;

import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;

final class MessageBubble {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd MMM yyyy");
    final Box row = new Box(Orientation.VERTICAL, 5);
    final Box bubble = new Box(Orientation.VERTICAL, 2);
    private final Label date = new Label(""), quote = new Label("");
    private final Label unreadDivider = new Label(tr("Unread messages"));
    private final Revealer unreadReveal = new Revealer();
    private ConversationMessage message;
    private final ChatHistory.Actions actions;
    private final Box meta = new Box(Orientation.HORIZONTAL, 5);
    private final Label time = new Label("");
    private final Box deliveryMark = new Box(Orientation.HORIZONTAL, 0);
    private Label selectableText;
    private Button readMore;
    final MessageMenu menu;

    MessageBubble(ConversationMessage message, AttachmentWidgets attachment, ChatHistory.Actions actions) {
        this.message = message;
        this.actions = actions;
        row.setHexpand(true);
        date.addCssClass("sencentra-chat-date");
        date.setHalign(Align.CENTER);
        date.setVisible(false);
        row.append(date);
        unreadDivider.addCssClass("sencentra-unread-divider");
        unreadDivider.setHalign(Align.FILL);
        unreadReveal.setChild(unreadDivider);
        unreadReveal.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
        row.append(unreadReveal);
        bubble.addCssClass("sencentra-message");
        bubble.addCssClass(message.outgoing() ? "sencentra-outgoing" : "sencentra-incoming");
        bubble.setHalign(message.outgoing() ? Align.END : Align.START);
        bubble.setMarginStart(message.outgoing() ? 42 : 0);
        bubble.setMarginEnd(message.outgoing() ? 0 : 42);
        if (message.forwarded()) {
            Label forwarded = label(tr("Forwarded message"));
            forwarded.addCssClass("accent");
            forwarded.addCssClass("caption");
            bubble.append(forwarded);
        }
        if (message.replyToMessageId() != null) {
            quote.addCssClass("sencentra-message-quote");
            quote.setHalign(Align.FILL);
            quote.setXalign(0);
            quote.setEllipsize(EllipsizeMode.END);
            quote.setMaxWidthChars(45);
            Button reference = new Button();
            reference.setChild(quote);
            reference.addCssClass("flat");
            reference.setFocusOnClick(false);
            reference.setTooltipText(tr("Go to original message"));
            reference.onClicked(() -> {
                if (actions.available(this.message))
                    actions.jumpToReply(this.message);
            });
            bubble.append(reference);
        }
        if (attachment != null)
            bubble.append(attachment.info);
        meta.setHalign(Align.END);
        updateTime();
        time.addCssClass("dim-label");
        time.addCssClass("caption");
        meta.append(time);
        if (message.outgoing()) {
            deliveryMark.setValign(Align.CENTER);
            deliveryMark.setSizeRequest(14, 14);
            meta.append(deliveryMark);
            renderDeliveryStatus();
        }
        bubble.append(meta);
        renderText();
        Box line = new Box(Orientation.VERTICAL, 0);
        line.setHexpand(true);
        line.setHalign(Align.FILL);
        line.setCanTarget(true);
        line.append(bubble);
        row.append(line);
        GestureClick replyGesture = new GestureClick();
        replyGesture.setButton(1);
        replyGesture.setPropagationPhase(PropagationPhase.CAPTURE);
        replyGesture.onPressed((count, x, y) -> {
            if (overReplyExcludedWidget(line, line, x, y))
                return;
            if (count == 2 && actions.available(this.message)) {
                replyGesture.setState(EventSequenceState.CLAIMED);
                clearSelection();
                actions.reply(this.message);
            } else if (overLabel(line, x, y)) {
                replyGesture.setState(EventSequenceState.CLAIMED);
                clearSelection();
            }
        });
        line.addController(replyGesture);
        menu = new MessageMenu(line, bubble, () -> actions.available(this.message), actions::restoreFocus, items -> {
            items.add(REPLY, tr("Reply"), () -> actions.reply(this.message));
            if (hasText(this.message))
                items.add(COPY, tr("Copy text"), () -> bubble.getClipboard().setText(this.message.text()));
            if (this.message.outgoing())
                items.add(EDIT, attachment == null ? tr("Edit") : tr("Edit caption"), () -> actions.edit(this.message));
            if (attachment == null) {
                items.add(FORWARD, tr("Forward"), () -> actions.forward(this.message));
                if (this.message.outgoing() && "EXPIRED".equals(this.message.status()))
                    items.add(RETRY, tr("Retry"), () -> actions.retry(this.message));
            } else
                attachment.populateMenu(items);
            items.add(TRASH, tr("Delete…"), () -> actions.delete(this.message));
        });
        Button actionsButton = new Button();
        actionsButton.setIconName("view-more-symbolic");
        actionsButton.setTooltipText(tr("Message actions"));
        actionsButton.addCssClass("flat");
        actionsButton.addCssClass("sencentra-message-actions");
        actionsButton.setVisible(false);
        actionsButton.onClicked(menu::open);
        meta.append(actionsButton);
        line.onMap(() -> {
            boolean compact = line.getRoot() instanceof Widget root && root.hasCssClass("sencentra-compact");
            actionsButton.setVisible(compact);
            int inset = compact ? 22 : 42;
            bubble.setMarginStart(message.outgoing() ? inset : 0);
            bubble.setMarginEnd(message.outgoing() ? 0 : inset);
        });
        if (attachment != null)
            attachment.onMenu(menu::open);
    }

    void update(ConversationMessage next) {
        ConversationMessage previous = message;
        message = next;
        if (!Objects.equals(previous.text(), next.text()))
            renderText();
        if (previous.edited() != next.edited())
            updateTime();
        if (next.outgoing() && !Objects.equals(previous.status(), next.status()))
            renderDeliveryStatus();
        if (hasText(previous) != hasText(next)
                || "EXPIRED".equals(previous.status()) != "EXPIRED".equals(next.status()))
            menu.dispose();
    }

    private static boolean hasText(ConversationMessage value) {
        return value.text() != null && !value.text().isEmpty();
    }

    private void renderText() {
        if (!hasText(message)) {
            if (selectableText != null) {
                UiUpdates.text(selectableText, "");
                UiUpdates.visible(selectableText, false);
            }
            if (readMore != null)
                UiUpdates.visible(readMore, false);
            return;
        }
        String full = message.text();
        int end = MessageText.previewEnd(full);
        boolean truncated = end < full.length();
        String preview = truncated ? full.substring(0, end) + "…" : full;
        if (selectableText == null) {
            selectableText = label(preview);
            selectableText.setMaxWidthChars(52);
            selectableText.setSelectable(true);
            selectableText.setXalign(0);
            var selectionEvents = new EventControllerLegacy();
            selectionEvents.setPropagationPhase(PropagationPhase.CAPTURE);
            selectionEvents.onEvent(event -> event instanceof ButtonEvent button && button.getButton() != 1);
            selectableText.addController(selectionEvents);
            bubble.insertChildAfter(selectableText, meta.getPrevSibling());
        } else
            UiUpdates.text(selectableText, preview);
        UiUpdates.visible(selectableText, true);
        if (truncated && readMore == null) {
            readMore = Button.withLabel(tr("Read more"));
            readMore.addCssClass("flat");
            readMore.addCssClass("accent");
            readMore.setHalign(Align.START);
            readMore.onClicked(() -> {
                if (hasText(message) && actions.available(message))
                    showFullText(bubble, message.text());
            });
            bubble.insertChildAfter(readMore, selectableText);
        }
        if (readMore != null)
            UiUpdates.visible(readMore, truncated);
    }

    private void updateTime() {
        UiUpdates.text(time, (message.edited() ? "edited · " : "") + TIME.format(at(message)));
    }

    private void renderDeliveryStatus() {
        String status = message.status();
        Widget previous = deliveryMark.getFirstChild();
        if (previous != null)
            deliveryMark.remove(previous);
        SencentraIcons.Kind kind = switch (status) {
            case "QUEUED" -> CLOCK;
            case "SENT" -> SENT;
            case "DELIVERED" -> DELIVERED;
            case "READ" -> READ;
            case "EXPIRED" -> DELIVERY_ERROR;
            default -> null;
        };
        Widget mark = kind == null ? new Label("·") : SencentraIcons.create(kind, 14);
        mark.setValign(Align.CENTER);
        mark.setTooltipText(switch (status) {
            case "QUEUED" -> tr("Waiting to send");
            case "SENT" -> "Sent, awaiting delivery";
            case "DELIVERED" -> tr("Delivered");
            case "READ" -> tr("Read");
            case "EXPIRED" -> tr("Delivery expired");
            default -> status;
        });

        deliveryMark.append(mark);
    }

    private static void showFullText(Widget parent, String text) {
        var dialog = new Dialog();
        dialog.setTitle(tr("Message"));
        dialog.setContentWidth(640);
        dialog.setContentHeight(480);
        var toolbar = new ToolbarView();
        toolbar.addTopBar(new HeaderBar());
        var reader = new TextView();
        reader.setEditable(false);
        reader.setWrapMode(WrapMode.WORD_CHAR);
        reader.setLeftMargin(16);
        reader.setRightMargin(16);
        reader.setTopMargin(12);
        reader.setBottomMargin(12);
        reader.getBuffer().setText(text, -1);
        var scroll = new ScrolledWindow();
        scroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        scroll.setVexpand(true);
        scroll.setChild(reader);
        toolbar.setContent(scroll);
        dialog.setChild(toolbar);
        dialog.present(parent);
    }

    private boolean overReplyExcludedWidget(Widget node, Box line, double x, double y) {
        if (!node.getVisible() || !node.getMapped())
            return false;
        if (Objects.equals(node, selectableText))
            return overText(line, x, y);
        if (node instanceof Button)
            return contains(node, line, x, y);
        for (Widget child = node.getFirstChild(); child != null; child = child.getNextSibling())
            if (overReplyExcludedWidget(child, line, x, y))
                return true;
        return false;
    }

    private boolean overLabel(Box line, double x, double y) {
        return selectableText != null && selectableText.getVisible() && selectableText.getMapped()
                && contains(selectableText, line, x, y);
    }

    private boolean overText(Box line, double x, double y) {
        if (!overLabel(line, x, y))
            return false;
        try (var arena = Arena.ofConfined()) {
            var bounds = new Rect(arena);
            if (!selectableText.computeBounds(line, bounds))
                return false;
            var offsetX = new Out<Integer>();
            var offsetY = new Out<Integer>();
            selectableText.getLayoutOffsets(offsetX, offsetY);
            Integer layoutX = offsetX.get();
            Integer layoutY = offsetY.get();
            if (layoutX == null || layoutY == null)
                return false;
            int px = (int) Math.floor((x - bounds.getX() - layoutX) * Pango.SCALE);
            int py = (int) Math.floor((y - bounds.getY() - layoutY) * Pango.SCALE);
            return selectableText.getLayout().xyToIndex(px, py, new Out<Integer>(), new Out<Integer>());
        }
    }

    private static boolean contains(Widget node, Box line, double x, double y) {
        try (var arena = Arena.ofConfined()) {
            var bounds = new Rect(arena);
            return node.computeBounds(line, bounds) && x >= bounds.getX() && y >= bounds.getY()
                    && x < bounds.getX() + bounds.getWidth() && y < bounds.getY() + bounds.getHeight();
        }
    }

    private static ZonedDateTime at(ConversationMessage item) {
        return Instant.ofEpochMilli(item.createdAt()).atZone(ZoneId.systemDefault());
    }

    void context(ConversationMessage previous, ConversationMessage original, boolean unreadBoundary) {
        UiUpdates.reveal(unreadReveal, unreadBoundary);
        boolean newDay = previous == null || !at(previous).toLocalDate().equals(at(message).toLocalDate());
        if (newDay)
            UiUpdates.text(date, DATE.format(at(message)));
        UiUpdates.visible(date, newDay);
        boolean grouped = previous != null && !unreadBoundary && !newDay && previous.outgoing() == message.outgoing()
                && Objects.equals(previous.sourceId(), message.sourceId())
                && message.createdAt() >= previous.createdAt() && message.createdAt() - previous.createdAt() <= 120_000;
        UiUpdates.css(bubble, "sencentra-grouped", grouped);
        int margin = grouped ? 0 : 4;
        if (row.getMarginTop() != margin)
            row.setMarginTop(margin);
        if (message.replyToMessageId() != null) {
            String preview = original == null ? tr("Original message not loaded")
                    : original.attachment() != null ? original.attachment().fileName()
                            : Objects.toString(original.text(), "");
            preview = MessageText.singleLine(preview, 100);
            UiUpdates.text(quote, original == null ? preview : (original.outgoing() ? tr("You: ") : tr("Reply: ")) + preview);
        }
    }

    void clearSelection() {
        if (selectableText != null)
            selectableText.selectRegion(0, 0);
    }

    void highlight(boolean value) {
        UiUpdates.css(bubble, "sencentra-highlight", value);
    }
}
