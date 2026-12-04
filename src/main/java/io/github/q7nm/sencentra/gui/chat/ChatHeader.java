package io.github.q7nm.sencentra.gui.chat;

import io.github.q7nm.sencentra.gui.widgets.AvatarImages;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.pango.EllipsizeMode;

final class ChatHeader {
    private final Box root = new Box(Orientation.HORIZONTAL, 8);
    final Button profile = new Button(), search = new Button();
    final Label title = new Label(""), status = new Label(""), typing = new Label(""),
            connection = new Label("Checking…");
    private final AvatarView avatar = new AvatarView(44);
    private final byte[] placeholder = placeholder();

    ChatHeader() {
        root.addCssClass("sencentra-chat-header");
        Box identity = new Box(Orientation.HORIZONTAL, 10);
        identity.append(avatar.widget());
        Box labels = new Box(Orientation.VERTICAL, 3);
        labels.setHexpand(true);
        labels.setValign(Align.CENTER);
        for (Label label : new Label[] { title, status, typing }) {
            label.setHalign(Align.START);
            label.setWidthChars(1);
            label.setEllipsize(EllipsizeMode.END);
        }
        title.addCssClass("heading");
        status.addCssClass("dim-label");
        status.addCssClass("caption");
        typing.addCssClass("accent");
        typing.addCssClass("caption");
        status.setVisible(false);
        typing.setVisible(false);
        connection.setHalign(Align.START);
        connection.addCssClass("caption");
        Box secondary = new Box(Orientation.HORIZONTAL, 8);
        secondary.append(connection);
        secondary.append(status);
        secondary.append(typing);
        labels.append(title);
        labels.append(secondary);
        identity.append(labels);
        profile.setChild(identity);
        profile.setHexpand(true);
        profile.addCssClass("sencentra-chat-action");
        profile.setTooltipText("Contact and conversation");
        search.setChild(SencentraIcons.create(SencentraIcons.Kind.SEARCH));
        search.addCssClass("sencentra-chat-action");
        search.setTooltipText("Search chat");
        search.setValign(Align.CENTER);
        root.append(profile);
        root.append(search);
    }

    private static byte[] placeholder() {
        try {
            return AvatarImages.render(null, null, null, 88);
        } catch (Exception failure) {
            return null;
        }
    }

    Box widget() {
        return root;
    }

    void select(String name, byte[] image) {
        UiUpdates.text(title, name);
        avatar.setImage(image == null ? placeholder : image);
    }

    void update(String name, byte[] image, String detail) {
        UiUpdates.text(title, name);
        if (image != null)
            avatar.setImage(image);
        UiUpdates.text(status, detail == null ? "" : detail);
        UiUpdates.visible(status, detail != null && !detail.isBlank() && !typing.getVisible());
    }
}
