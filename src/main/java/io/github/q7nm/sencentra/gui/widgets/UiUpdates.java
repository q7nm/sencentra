package io.github.q7nm.sencentra.gui.widgets;

import java.util.Objects;

import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.Widget;

public final class UiUpdates {

    private UiUpdates() {
    }

    public static void text(Label label, String value) {
        if (!Objects.equals(label.getText(), value))
            label.setText(value);
    }

    public static void caption(Button button, String value) {
        if (!Objects.equals(button.getLabel(), value))
            button.setLabel(value);
    }

    public static void visible(Widget widget, boolean value) {
        if (widget.getVisible() != value)
            widget.setVisible(value);
    }

    public static void sensitive(Widget widget, boolean value) {
        if (widget.getSensitive() != value)
            widget.setSensitive(value);
    }

    public static void css(Widget widget, String name, boolean value) {
        if (widget.hasCssClass(name) == value)
            return;
        if (value)
            widget.addCssClass(name);
        else
            widget.removeCssClass(name);
    }

    public static void reveal(Revealer widget, boolean value) {
        if (widget.getRevealChild() != value)
            widget.setRevealChild(value);
    }

    public static void tooltip(Widget widget, String value) {
        if (!Objects.equals(widget.getTooltipText(), value))
            widget.setTooltipText(value);
    }
}
