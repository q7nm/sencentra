package io.github.q7nm.sencentra.gui.widgets;

import org.gnome.adw.AlertDialog;
import org.gnome.adw.ApplicationWindow;
import org.gnome.adw.ResponseAppearance;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.CheckButton;
import org.gnome.gtk.DropDown;
import org.gnome.gtk.Entry;
import org.gnome.gtk.EventControllerKey;
import org.gnome.gtk.GestureClick;
import org.gnome.gtk.EventSequenceState;
import org.gnome.gtk.Widget;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Picture;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.StringList;
import org.gnome.gtk.TextIter;
import org.gnome.gtk.TextView;
import org.gnome.gtk.Window;
import org.gnome.pango.EllipsizeMode;
import org.gnome.pango.WrapMode;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import org.gnome.gdk.Texture;
import java.lang.foreign.Arena;
import java.util.Arrays;

public final class GtkWidgets {
    private GtkWidgets() {
    }

    public static Label label(String text) {
        Label label = new Label(text == null ? "" : text);
        label.setHalign(Align.START);
        label.setWrap(true);
        label.setWrapMode(WrapMode.WORD_CHAR);
        label.setMaxWidthChars(58);
        return label;
    }

    public static Label copyableLabel(String text) {
        Label label = label(text);
        label.setSelectable(true);
        return label;
    }

    public static void compactLabel(Label label) {
        label.setHalign(Align.START);
        label.setEllipsize(EllipsizeMode.END);
        label.setWidthChars(1);
    }

    public static Box copyableRow(String title, String value, String tooltip) {
        Box row = new Box(Orientation.VERTICAL, 5);
        Label heading = label(title);
        heading.addCssClass("dim-label");
        Box line = new Box(Orientation.HORIZONTAL, 8);
        Label text = copyableLabel(value);
        text.addCssClass("monospace");
        text.setHexpand(true);
        Button copy = new Button();
        copy.setChild(SencentraIcons.create(SencentraIcons.Kind.COPY));
        copy.addCssClass("sencentra-chat-action");
        copy.setTooltipText(tooltip);
        copy.onClicked(() -> copy.getClipboard().setText(value));
        line.append(text);
        line.append(copy);
        row.append(heading);
        row.append(line);
        return row;
    }

    public static void configureVerticalScroll(ScrolledWindow scroll) {
        scroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        scroll.setOverlayScrolling(false);
    }

    public static ScrolledWindow scroll(Box child) {
        var scroll = new ScrolledWindow();
        scroll.setPolicy(PolicyType.AUTOMATIC, PolicyType.AUTOMATIC);
        scroll.setOverlayScrolling(false);
        scroll.setVexpand(true);
        child.setMarginEnd(child.getMarginEnd() + 6);
        scroll.setChild(child);
        return scroll;
    }

    public static void clear(Box box) {
        while (box.getFirstChild() != null)
            box.remove(box.getFirstChild());
    }

    public static Button button(Box box, String text, Runnable action) {
        var button = new Button();
        button.setChild(label(text));
        button.onClicked(action::run);
        box.append(button);
        return button;
    }

    public static void mouseBack(Widget widget, BooleanSupplier back) {
        var gesture = new GestureClick();
        gesture.setButton(8);
        gesture.setPropagationPhase(PropagationPhase.CAPTURE);
        gesture.onPressed((count, x, y) -> {
            if (back.getAsBoolean())
                gesture.setState(EventSequenceState.CLAIMED);
        });
        widget.addController(gesture);
    }

    public static void closeOnEscape(Window window) {
        closeOnEscape(window, () -> false);
    }

    public static void closeOnEscape(Window window, BooleanSupplier back) {
        EventControllerKey keys = new EventControllerKey();
        keys.setPropagationPhase(PropagationPhase.CAPTURE);
        keys.onKeyPressed((key, code, modifiers) -> {
            if (key != 0xff1b)
                return false;
            if (window instanceof org.gnome.adw.Window adw && adw.getVisibleDialog() != null)
                return false;
            if (window instanceof ApplicationWindow adw && adw.getVisibleDialog() != null)
                return false;
            if (!back.getAsBoolean())
                window.close();
            return true;
        });
        window.addController(keys);
    }

    public static void confirm(Window parent, String prompt, String accept, Runnable action) {
        confirm(parent, prompt, accept, action, () -> {
        });
    }

    public static void confirm(Window parent, String prompt, String accept, Runnable action, Runnable cancelled) {
        var dialog = new AlertDialog("Confirm action", prompt);
        dialog.addResponse("cancel", "Cancel");
        dialog.addResponse("accept", accept);
        dialog.setResponseAppearance("accept", ResponseAppearance.SUGGESTED);
        dialog.setCloseResponse("cancel");
        dialog.setDefaultResponse("cancel");
        dialog.choose(parent, null, result -> {
            String response;
            try {
                response = dialog.chooseFinish(result);
            } catch (Exception error) {
                cancelled.run();
                return;
            }
            if ("accept".equals(response))
                action.run();
            else
                cancelled.run();
        });
    }

    public static DropDown choices(String... options) {
        StringList model = new StringList();
        for (String option : options)
            model.append(Objects.requireNonNull(option));
        return new DropDown(model, null);
    }

    public static Entry entry(Box box, String title, String value, int max) {
        box.append(label(title));
        Entry entry = FormFields.input(value, null, max);
        box.append(entry);
        return entry;
    }

    public static String text(TextView view) {
        try (Arena arena = Arena.ofConfined()) {
            var start = new TextIter(arena);
            var end = new TextIter(arena);
            var buffer = view.getBuffer();
            buffer.getStartIter(start);
            buffer.getEndIter(end);
            return buffer.getText(start, end, true);
        }
    }

    public static void image(Picture picture, byte[] bytes) {
        try {
            picture.setPaintable(bytes == null ? null : Texture.fromBytes(bytes));
        } catch (Exception e) {
            picture.setPaintable(null);
        } finally {
            if (bytes != null)
                Arrays.fill(bytes, (byte) 0);
        }
    }

    public static void avatar(Picture picture, byte[] bytes, String name, String identity) {
        try {
            String label = name == null || name.equals(identity) || name.matches("[0-9a-fA-F]{64}") ? null : name;
            image(picture, AvatarImages.render(bytes, label, identity));
        } catch (Exception error) {
            picture.setPaintable(null);
        } finally {
            if (bytes != null)
                Arrays.fill(bytes, (byte) 0);
        }
    }

    public static CheckButton check(Box box, String text, boolean active) {
        CheckButton control = new CheckButton();
        control.setChild(label(text));
        control.setActive(active);
        box.append(control);
        return control;
    }
}
