package io.github.q7nm.sencentra.gui.widgets;

import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;

public final class GtkMotion {

    private GtkMotion() {
    }

    public static void slide(Stack stack, String page, boolean forward) {
        if (page.equals(stack.getVisibleChildName()))
            return;
        stack.setVisibleChildFull(page, forward ? StackTransitionType.SLIDE_LEFT : StackTransitionType.SLIDE_RIGHT);
    }
}
