package io.github.q7nm.sencentra.gui.dialogs;

import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.copyableLabel;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;

final class ProfileIdentityView {
    private ProfileIdentityView() {
    }

    static Box header(AvatarView avatar, String name, Label... fields) {
        Box root = new Box(Orientation.HORIZONTAL, 12);
        avatar.widget().setHalign(Align.START);
        avatar.widget().setValign(Align.CENTER);
        root.append(avatar.widget());
        Box details = new Box(Orientation.VERTICAL, 4);
        details.setHexpand(true);
        details.setValign(Align.CENTER);
        Label title = label(name);
        title.addCssClass("title-2");
        details.append(title);
        for (Label field : fields)
            details.append(field);
        root.append(details);
        return root;
    }

    static Box nodeIdRow(String peer) {
        Box row = new Box(Orientation.VERTICAL, 5);
        Label heading = label("Node ID");
        heading.addCssClass("dim-label");
        Box line = new Box(Orientation.HORIZONTAL, 8);
        Label id = copyableLabel(peer);
        id.addCssClass("monospace");
        id.setHexpand(true);
        Button copy = new Button();
        copy.setChild(SencentraIcons.create(SencentraIcons.Kind.COPY));
        copy.addCssClass("sencentra-chat-action");
        copy.setTooltipText("Copy Node ID");
        copy.onClicked(() -> copy.getClipboard().setText(peer));
        line.append(id);
        line.append(copy);
        row.append(heading);
        row.append(line);
        return row;
    }
}
