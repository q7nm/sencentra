package io.github.q7nm.sencentra.gui.chat;

import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Overlay;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import org.gnome.gtk.TextView;
import org.gnome.gtk.WrapMode;
import org.gnome.pango.EllipsizeMode;

final class ChatComposer {
    final TextView field = new TextView();
    final Button send = new Button(), attach = new Button(), cancel = new Button();
    final Label context = new Label("");
    private final Box root = new Box(Orientation.VERTICAL, 4);
    private final Revealer contextReveal = new Revealer();
    private final Stack sendIcons = new Stack();
    private final Label placeholder = new Label("Write a message…");

    ChatComposer() {
        root.addCssClass("sencentra-composer");
        root.setMarginStart(12);
        root.setMarginEnd(12);
        root.setMarginBottom(10);
        Box contextRow = new Box(Orientation.HORIZONTAL, 8);
        contextRow.addCssClass("sencentra-composer-context");
        context.setHexpand(true);
        context.setHalign(Align.START);
        context.setXalign(0);
        context.setWidthChars(1);
        context.setEllipsize(EllipsizeMode.END);
        contextRow.append(context);
        icon(cancel, SencentraIcons.Kind.CLOSE, "Cancel reply or edit");
        contextRow.append(cancel);
        contextReveal.setChild(contextRow);
        contextReveal.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
        root.append(contextReveal);

        Box row = new Box(Orientation.HORIZONTAL, 6);
        row.setValign(Align.END);
        icon(attach, SencentraIcons.Kind.PAPERCLIP, "Attach file or photo");
        row.append(attach);
        field.setWrapMode(WrapMode.WORD_CHAR);
        field.setLeftMargin(12);
        field.setRightMargin(12);
        field.setTopMargin(8);
        field.setBottomMargin(8);
        field.addCssClass("sencentra-composer-text");
        ScrolledWindow input = boundedInput(field, 36, 146);
        Overlay overlay = new Overlay();
        overlay.setChild(input);
        overlay.setHexpand(true);
        placeholder.addCssClass("dim-label");
        placeholder.setHalign(Align.START);
        placeholder.setValign(Align.START);
        placeholder.setMarginStart(12);
        placeholder.setMarginTop(8);
        placeholder.setCanTarget(false);
        overlay.addOverlay(placeholder);
        overlay.setMeasureOverlay(placeholder, false);
        row.append(overlay);
        sendIcons.addNamed(SencentraIcons.create(SencentraIcons.Kind.SEND, 20), "send");
        sendIcons.addNamed(SencentraIcons.create(SencentraIcons.Kind.SAVE_EDIT, 20), "edit");
        sendIcons.setTransitionType(StackTransitionType.CROSSFADE);
        sendIcons.setVisibleChildName("send");
        send.setChild(sendIcons);
        send.addCssClass("sencentra-composer-send");
        send.setSizeRequest(40, 40);
        send.setValign(Align.END);
        send.setFocusOnClick(false);
        row.append(send);
        root.append(row);
    }

    static ScrolledWindow boundedInput(TextView field, int minimum, int maximum) {
        ScrolledWindow input = new ScrolledWindow();
        input.setPolicy(PolicyType.NEVER, PolicyType.EXTERNAL);
        input.setOverlayScrolling(false);
        input.setPropagateNaturalWidth(false);
        input.setPropagateNaturalHeight(true);
        input.setMinContentHeight(minimum);
        input.setMaxContentHeight(maximum);
        input.setChild(field);
        input.addCssClass("sencentra-composer-input");
        return input;
    }

    private static void icon(Button button, SencentraIcons.Kind kind, String tooltip) {
        button.setChild(SencentraIcons.create(kind, 20));
        button.addCssClass("sencentra-chat-action");
        button.setSizeRequest(40, 40);
        button.setValign(Align.END);
        button.setTooltipText(tooltip);
        button.setFocusOnClick(false);
    }

    Box widget() {
        return root;
    }

    void update(boolean selected, boolean enabled, boolean pending, boolean editing, boolean replying,
            String description, String text) {
        UiUpdates.visible(root, selected);
        UiUpdates.sensitive(field, enabled);
        boolean editable = enabled && !pending;
        if (field.getEditable() != editable)
            field.setEditable(editable);
        UiUpdates.sensitive(attach, enabled && !editing);
        UiUpdates.sensitive(send, enabled && !pending && !text.isBlank());
        UiUpdates.sensitive(cancel, enabled);
        UiUpdates.text(context, description);
        UiUpdates.reveal(contextReveal, editing || replying);
        UiUpdates.visible(placeholder, text.isEmpty());
        UiUpdates.tooltip(send, editing ? "Save edit" : "Send message");
        String page = editing ? "edit" : "send";
        if (!page.equals(sendIcons.getVisibleChildName()))
            sendIcons.setVisibleChildName(page);
    }
}
