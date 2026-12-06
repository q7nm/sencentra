package io.github.q7nm.sencentra.gui.widgets;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;

import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.CheckButton;
import org.gnome.gtk.CssProvider;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Gtk;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Separator;
import org.gnome.gtk.TextView;
import org.gnome.gtk.Widget;
import org.gnome.gtk.Window;
import org.gnome.gtk.WrapMode;

public final class FormFields {

    private static CssProvider styles;

    private FormFields() {
    }

    public static void install(Window window) {
        if (styles != null)
            return;
        styles = new CssProvider();
        styles.loadFromString("""
                        .sencentra-dialog button, .sencentra-form-card button, .sencentra-dialog passwordentry,
                        .sencentra-form-card passwordentry, .sencentra-form-card dropdown {
                            border-radius: 9px;
                        }
                        .sencentra-dialog button.suggested-action, .sencentra-settings .sencentra-settings-card button.suggested-action {
                            background-image: none;
                            background-color: #4879c5;
                            color: white;
                        }
                        .sencentra-dialog button.suggested-action:hover, .sencentra-settings .sencentra-settings-card button.suggested-action:hover {
                            background-color: #398de5;
                        }
                        .sencentra-dialog button.suggested-action:disabled, .sencentra-settings .sencentra-settings-card button.suggested-action:disabled {
                            opacity: 0.6;
                        }
                        .sencentra-dialog button.suggested-action:active, .sencentra-settings .sencentra-settings-card button.suggested-action:active {
                            background-color: #315c88;
                        }
                        .sencentra-dialog button.flat, .sencentra-dialog button.sencentra-list-action {
                            background-image: none;
                            background-color: transparent;
                            box-shadow: none;
                            border: none;
                        }
                        .sencentra-dialog button.flat:hover, .sencentra-dialog button.sencentra-list-action:hover {
                            background-color: alpha(currentColor,0.075);
                        }
                        .sencentra-dialog button.sencentra-list-action {
                            padding: 10px 12px;
                        }
                        .sencentra-form-card passwordentry {
                            min-height: 28px;
                            padding: 4px 8px;
                        }
                        .sencentra-form-card {
                            background-color: alpha(currentColor, 0.055);
                            border: 1px solid alpha(currentColor, 0.10);
                            border-radius: 12px;
                            padding: 0;
                        }
                        entry.sencentra-form-entry {
                            border-radius: 8px;
                            min-height: 28px;
                            padding: 4px 8px;
                        }
                        .sencentra-form-text {
                            background-color: alpha(currentColor, 0.035);
                            border: 1px solid alpha(currentColor, 0.16);
                            border-radius: 8px;
                        }
                        .sencentra-form-text:focus-within {
                            border-color: alpha(currentColor, 0.48);
                        }
                        .sencentra-form-text textview, .sencentra-form-text textview text {
                            background-color: transparent;
                        }
                        .sencentra-form-card separator {
                            background-color: alpha(currentColor, 0.09);
                            min-height: 1px;
                        }
                        """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(), styles, 600);
    }

    public static Box card() {
        Box card = new Box(Orientation.VERTICAL, 0);
        card.addCssClass("sencentra-form-card");
        card.setHexpand(true);
        card.setHalign(Align.FILL);
        return card;
    }

    public static void append(Box card, Widget widget) {
        Separator separator = new Separator(Orientation.HORIZONTAL);
        boolean hasPrevious = card.getFirstChild() != null;
        if (hasPrevious)
            card.append(separator);
        Box row = new Box(Orientation.VERTICAL, 4);
        row.setMarginStart(16);
        row.setMarginEnd(16);
        row.setMarginTop(12);
        row.setMarginBottom(12);
        row.append(widget);
        card.append(row);
        Runnable visibility = () -> {
            row.setVisible(widget.getVisible());
            if (hasPrevious)
                separator.setVisible(widget.getVisible());
        };
        widget.onNotify("visible", ignored -> visibility.run());
        visibility.run();
    }

    public static CheckButton[] radioChoices(Box container, Orientation orientation, int selected, String... options) {
        if (options.length == 0 || selected < 0 || selected >= options.length)
            throw new IllegalArgumentException("Invalid choices");
        Box row = new Box(orientation, orientation == Orientation.HORIZONTAL ? 12 : 8);
        CheckButton[] choices = new CheckButton[options.length];
        for (int i = 0; i < options.length; i++) {
            choices[i] = GtkWidgets.check(row, options[i], false);
            if (i > 0)
                choices[i].setGroup(choices[0]);
        }
        choices[selected].setActive(true);
        container.append(row);
        return choices;
    }

    public static int selectedChoice(CheckButton[] choices) {
        for (int i = 0; i < choices.length; i++)
            if (choices[i].getActive())
                return i;
        return -1;
    }

    public static Entry input(String value, String placeholder, int max) {
        Entry field = new Entry();
        field.addCssClass("sencentra-form-entry");
        field.setMaxLength(max);
        field.setText(value == null ? "" : value);
        if (placeholder != null)
            field.setPlaceholderText(placeholder);
        field.setWidthChars(10);
        field.setMaxWidthChars(18);
        field.setHexpand(true);
        field.setHalign(Align.FILL);
        return field;
    }

    public static TextView multiline(Box card, String title, String value, int height, Widget accessory) {
        Box contents = new Box(Orientation.VERTICAL, 5);
        Box heading = new Box(Orientation.HORIZONTAL, 8);
        Label caption = label(title);
        caption.addCssClass("dim-label");
        caption.setHexpand(true);
        heading.append(caption);
        heading.append(accessory);
        TextView field = new TextView();
        field.setWrapMode(WrapMode.WORD_CHAR);
        field.setLeftMargin(8);
        field.setRightMargin(8);
        field.setTopMargin(8);
        field.setBottomMargin(8);
        field.getBuffer().setText(value == null ? "" : value, -1);
        ScrolledWindow scroll = new ScrolledWindow();
        GtkWidgets.configureVerticalScroll(scroll);
        scroll.setPropagateNaturalHeight(false);
        scroll.setSizeRequest(-1, height);
        scroll.addCssClass("sencentra-form-text");
        scroll.setChild(field);
        contents.append(heading);
        contents.append(scroll);
        append(card, contents);
        return field;
    }

    public static Entry entry(Box card, String title, String value, String placeholder, int max) {
        Box contents = new Box(Orientation.VERTICAL, 5);
        Label caption = label(title);
        caption.addCssClass("dim-label");
        Entry field = input(value, placeholder, max);
        contents.append(caption);
        contents.append(field);
        append(card, contents);
        return field;
    }
}
