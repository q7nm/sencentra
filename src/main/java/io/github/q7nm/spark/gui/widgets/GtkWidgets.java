package io.github.q7nm.spark.gui.widgets;
import org.gnome.gtk.*;
import org.gnome.gdk.Texture;
import java.lang.foreign.Arena;
import java.util.Arrays;

public final class GtkWidgets {
    private GtkWidgets() {}
    public static Label label(String text) {
        Label label = new Label(text == null ? "" : text);
        label.setHalign(Align.START);
        label.setWrap(true);
        label.setWrapMode(org.gnome.pango.WrapMode.WORD_CHAR);
        label.setMaxWidthChars(58);
        return label;
    }

    public static Label copyableLabel(String text) {
        Label label = label(text);
        label.setSelectable(true);
        return label;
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
        while (box.getFirstChild() != null) box.remove(box.getFirstChild());
    }

    public static Button button(Box box, String text, Runnable action) {
        var button = new Button();
        button.setChild(label(text));
        button.onClicked(action::run);
        box.append(button);
        return button;
    }

    public static DropDown choices(String... options) {
        StringList model=new StringList();
        for(String option:options) model.append(java.util.Objects.requireNonNull(option));
        return new DropDown(model,null);
    }

    public static Entry entry(Box box, String title, String value, int max) {
        box.append(label(title));
        Entry entry = new Entry();
        entry.setMaxLength(max);
        entry.setText(value == null ? "" : value);
        box.append(entry);
        return entry;
    }

    public static String text(TextView view) {
        try (Arena arena = Arena.ofConfined()) {
            var start = new TextIter(arena);
            var end = new TextIter(arena);
            view.getBuffer().getStartIter(start);
            view.getBuffer().getEndIter(end);
            return view.getBuffer().getText(start,end,true);
        }
    }

    public static void image(Picture picture, byte[] bytes) {
        try { picture.setPaintable(bytes == null ? null : Texture.fromBytes(bytes)); }
        catch (Exception e) { picture.setPaintable(null); }
        finally { if (bytes != null) Arrays.fill(bytes,(byte)0); }
    }


    public static void avatar(Picture picture, byte[] bytes, String name, String identity) {
        try {
            String label = name == null || name.equals(identity) || name.matches("[0-9a-fA-F]{64}") ? null : name;
            image(picture, AvatarImages.render(bytes,label,identity));
        } catch (Exception error) { picture.setPaintable(null); }
        finally { if (bytes != null) Arrays.fill(bytes,(byte)0); }
    }

    public static CheckButton check(Box box,String text,boolean active) {
        CheckButton control = new CheckButton();
        control.setChild(label(text));
        control.setActive(active);
        box.append(control);
        return control;
    }
}
