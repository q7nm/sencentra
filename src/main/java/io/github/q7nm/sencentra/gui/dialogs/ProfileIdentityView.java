package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.copyableRow;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;

import io.github.q7nm.sencentra.gui.widgets.AvatarView;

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
        return copyableRow(tr("Node ID"), peer, tr("Copy Node ID"));
    }
}
