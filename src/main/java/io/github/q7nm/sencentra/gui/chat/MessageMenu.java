package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;

import java.lang.foreign.Arena;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.gnome.gdk.ModifierType;
import org.gnome.gdk.Rectangle;
import org.gnome.graphene.Rect;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.EventControllerKey;
import org.gnome.gtk.EventSequenceState;
import org.gnome.gtk.GestureClick;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.Popover;
import org.gnome.gtk.PositionType;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Widget;

import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;

final class MessageMenu {

    @FunctionalInterface
    interface Items {

        void add(SencentraIcons.Kind icon, String title, Runnable action);
    }

    private final Box anchor;
    private final Box popupAnchor;
    private final BooleanSupplier available;
    private final Consumer<Items> populate;
    private final Runnable returnFocus;
    private Popover active;
    private Widget keyboardFocus;

    MessageMenu(Box anchor, Box popupAnchor, BooleanSupplier available, Runnable returnFocus,
            Consumer<Items> populate) {
        this.anchor = anchor;
        this.popupAnchor = popupAnchor;
        this.available = available;
        this.populate = populate;
        this.returnFocus = returnFocus;
        anchor.setFocusable(true);
        GestureClick click = new GestureClick();
        click.setButton(3);
        click.setPropagationPhase(PropagationPhase.CAPTURE);
        click.onPressed((count, x, y) -> {
            if (!available.getAsBoolean())
                return;
            click.setState(EventSequenceState.CLAIMED);
            openAt((int) Math.floor(x), (int) Math.floor(y), false);
        });
        anchor.addController(click);
        EventControllerKey keys = new EventControllerKey();
        keys.setPropagationPhase(PropagationPhase.CAPTURE);
        keys.onKeyPressed((key, code, modifiers) -> {
            if (key != 0xff67 && !(key == 0xffc7 && modifiers.contains(ModifierType.SHIFT_MASK)))
                return false;
            if (!available.getAsBoolean())
                return false;
            open(true);
            return true;
        });
        anchor.addController(keys);
        anchor.onUnmap(this::dispose);
    }

    void open() {
        open(false);
    }

    private void open(boolean keyboard) {
        try (var arena = Arena.ofConfined()) {
            var bounds = new Rect(arena);
            if (popupAnchor.computeBounds(anchor, bounds)) {
                openAt((int) (bounds.getX() + bounds.getWidth() / 2), (int) (bounds.getY() + bounds.getHeight()),
                        keyboard);
                return;
            }
        }
        openAt(anchor.getWidth() / 2, anchor.getHeight() / 2, keyboard);
    }

    private void openAt(int x, int y, boolean keyboard) {
        if (active != null || !available.getAsBoolean())
            return;
        Popover popup = new Popover();
        popup.setHasArrow(false);
        Box items = new Box(Orientation.VERTICAL, 2);
        items.setMarginTop(4);
        items.setMarginBottom(4);
        items.setMarginStart(4);
        items.setMarginEnd(4);
        populate.accept((icon, title, action) -> {
            Button button = new Button();
            button.addCssClass("flat");
            button.addCssClass("sencentra-touch-target");
            Box row = new Box(Orientation.HORIZONTAL, 10);
            row.append(SencentraIcons.create(icon));
            Label text = label(title);
            text.setHexpand(true);
            row.append(text);
            button.setChild(row);
            button.setHalign(Align.FILL);
            if (title.startsWith("Delete") || title.startsWith("Reject") || title.startsWith("Cancel transfer"))
                button.addCssClass("destructive-action");
            button.onClicked(() -> {
                dismiss();
                if (available.getAsBoolean())
                    action.run();
            });
            items.append(button);
        });
        if (items.getFirstChild() == null)
            return;
        var root = anchor.getRoot();
        keyboardFocus = keyboard && root != null ? root.getFocus() : null;
        active = popup;
        PositionType position = PositionType.BOTTOM;
        if (root instanceof Widget window && window.hasCssClass("sencentra-compact")) {
            int height = window.getHeight();
            var scroll = new ScrolledWindow();
            scroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
            scroll.setMaxContentHeight(Math.max(96, height / 2 - 32));
            scroll.setPropagateNaturalWidth(true);
            scroll.setPropagateNaturalHeight(true);
            scroll.setChild(items);
            popup.setChild(scroll);
            try (var arena = Arena.ofConfined()) {
                var bounds = new Rect(arena);
                if (anchor.computeBounds(window, bounds) && bounds.getY() + y > height / 2.0)
                    position = PositionType.TOP;
            }
        } else {
            popup.setChild(items);
        }
        EventControllerKey closeKeys = new EventControllerKey();
        closeKeys.setPropagationPhase(PropagationPhase.CAPTURE);
        closeKeys.onKeyPressed((key, code, modifiers) -> key == 0xff1b && dismiss());
        popup.addController(closeKeys);
        popup.onClosed(() -> {
            if (active == popup) {
                active = null;
                restoreFocus();
                keyboardFocus = null;
                if (popup.getParent() != null)
                    popup.unparent();
            }
        });
        try {
            popup.setParent(popupAnchor);
            popup.setPosition(position);
            pointAt(popup, x, y);
            popup.popup();
        } catch (RuntimeException failure) {
            dispose();
            System.err.println("[sencentra] Message menu failed: " + failure.getMessage());
        }
    }

    private void pointAt(Popover popup, int x, int y) {
        try (var arena = Arena.ofConfined()) {
            var bounds = new Rect(arena);
            if (!popupAnchor.computeBounds(anchor, bounds))
                return;
            int localX = (int) Math.floor(x - bounds.getX());
            int localY = (int) Math.floor(y - bounds.getY());
            var point = new Rectangle(localX, localY, 1, 1, arena);
            popup.setPointingTo(point);
        } catch (RuntimeException failure) {
            System.err.println("[sencentra] Message menu positioning failed: " + failure.getMessage());
        }
    }

    boolean isOpen() {
        return active != null;
    }

    boolean dismiss() {
        Popover popup = active;
        if (popup == null)
            return false;
        restoreFocus();
        popup.popdown();
        return true;
    }

    void dispose() {
        Popover popup = active;
        if (popup == null)
            return;
        active = null;
        keyboardFocus = null;
        popup.popdown();
        if (popup.getParent() != null)
            popup.unparent();
    }

    private void restoreFocus() {
        if (!anchor.getMapped() || !anchor.isSensitive())
            return;
        var root = anchor.getRoot();
        if (root == null)
            return;
        Widget focus = root.getFocus();
        if (focus != null && !focus.equals(anchor) && !focus.isAncestor(anchor))
            return;
        Widget previous = keyboardFocus;
        if (previous != null && previous.getMapped() && previous.isSensitive()
                && Objects.equals(previous.getRoot(), root)) {
            root.setFocus(previous);
            return;
        }
        returnFocus.run();
        focus = root.getFocus();
        if (focus != null && (focus.equals(anchor) || focus.isAncestor(anchor)))
            root.setFocus(null);
    }
}
