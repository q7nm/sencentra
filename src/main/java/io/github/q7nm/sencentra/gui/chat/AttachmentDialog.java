package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.button;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.check;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.text;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.function.Consumer;

import org.gnome.adw.Dialog;
import org.gnome.adw.HeaderBar;
import org.gnome.adw.ToolbarView;
import org.gnome.gdk.ModifierType;
import org.gnome.gdk.Texture;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.CheckButton;
import org.gnome.gtk.EventControllerKey;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Picture;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.TextView;
import org.gnome.gtk.Window;
import org.gnome.gtk.WrapMode;
import org.javagi.base.GErrorException;

import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.gui.AttachmentSize;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;

final class AttachmentDialog {

    record Selection(boolean compressed, String caption) {
    }

    record Preview(String name, long size, byte[] image) {
    }

    private AttachmentDialog() {
    }

    static Preview prepare(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Choose a regular file");
        long size = Files.size(path);
        byte[] image = null;
        if (size > 0 && size <= ImageCompression.MAX_INPUT_BYTES) {
            try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] header = stream.readNBytes(8);
                boolean candidate = header.length >= 2 && (header[0] & 255) == 255 && (header[1] & 255) == 216
                        || header.length == 8
                                && Arrays.equals(header, new byte[] { (byte) 137, 80, 78, 71, 13, 10, 26, 10 });
                if (candidate) {
                    byte[] rest = stream.readNBytes(ImageCompression.MAX_INPUT_BYTES - header.length + 1);
                    byte[] input = new byte[header.length + rest.length];
                    try {
                        System.arraycopy(header, 0, input, 0, header.length);
                        System.arraycopy(rest, 0, input, header.length, rest.length);
                        if (input.length <= ImageCompression.MAX_INPUT_BYTES)
                            image = ImageCompression.preview(input, 340);
                    } catch (IOException unsupported) {
                        image = null;
                    } finally {
                        Arrays.fill(input, (byte) 0);
                        Arrays.fill(rest, (byte) 0);
                    }
                }
            }
        }
        return new Preview(path.getFileName().toString(), size, image);
    }

    static void show(Window parent, Preview preview, String draft, Consumer<Selection> accepted, Runnable cancelled) {
        Dialog dialog = new Dialog();
        boolean photo = preview.image() != null;
        dialog.setTitle(photo ? tr("Send an image") : tr("Send a file"));
        dialog.setContentWidth(420);

        Box body = new Box(Orientation.VERTICAL, 12);
        body.setMarginStart(20);
        body.setMarginEnd(20);
        body.setMarginTop(20);
        body.setMarginBottom(20);
        Label title = label(photo ? tr("Send an image") : tr("Send a file"));
        title.addCssClass("title-2");
        body.append(title);
        Box views = new Box(Orientation.VERTICAL, 0);
        Revealer fileReveal = modeReveal(), photoReveal = modeReveal();
        Box file = new Box(Orientation.HORIZONTAL, 10);
        file.addCssClass("sencentra-attachment-summary");
        file.addCssClass("card");
        file.setValign(Align.CENTER);
        var fileIcon = SencentraIcons.create(SencentraIcons.Kind.DOCUMENT, 28);
        fileIcon.setValign(Align.CENTER);
        file.append(fileIcon);
        Box details = new Box(Orientation.VERTICAL, 3);
        details.setHexpand(true);
        details.setValign(Align.CENTER);
        Label filename = label(preview.name());
        filename.addCssClass("heading");
        details.append(filename);
        Label size = label(AttachmentSize.format(preview.size()));
        size.addCssClass("dim-label");
        details.append(size);
        file.append(details);
        fileReveal.setChild(file);
        views.append(fileReveal);
        if (photo) {
            Picture picture = new Picture();
            picture.setCanShrink(true);
            try {
                var texture = Texture.fromBytes(preview.image());
                double width = Math.min(340, Math.max(1, parent.getWidth() - 52));
                double height = Math.min(300, Math.max(120, parent.getHeight() / 2));
                double scale = Math.min(width / texture.getWidth(), height / texture.getHeight());
                picture.setSizeRequest(Math.max(1, (int) Math.round(texture.getWidth() * scale)),
                        Math.max(1, (int) Math.round(texture.getHeight() * scale)));
                picture.setPaintable(texture);
            } catch (GErrorException invalid) {
                throw new IllegalStateException("Could not decode attachment preview", invalid);
            } finally {
                Arrays.fill(preview.image(), (byte) 0);
            }
            picture.setHalign(Align.CENTER);
            picture.setValign(Align.CENTER);
            photoReveal.setChild(picture);
            views.append(photoReveal);
        }
        fileReveal.setRevealChild(!photo);
        photoReveal.setRevealChild(photo);
        body.append(views);
        CheckButton asFile = check(body, tr("Send as file"), !photo);
        asFile.setVisible(photo);
        asFile.onToggled(() -> {
            boolean original = asFile.getActive();
            fileReveal.setRevealChild(original);
            photoReveal.setRevealChild(!original);
            UiUpdates.text(title, original ? tr("Send a file") : tr("Send an image"));
            dialog.setTitle(original ? tr("Send a file") : tr("Send an image"));
        });
        body.append(label(tr("Caption")));
        TextView caption = new TextView();
        caption.setWrapMode(WrapMode.WORD_CHAR);
        caption.getBuffer().setText(draft, -1);
        caption.setLeftMargin(12);
        caption.setRightMargin(12);
        caption.setTopMargin(8);
        caption.setBottomMargin(8);
        caption.addCssClass("sencentra-composer-text");
        body.append(ChatComposer.boundedInput(caption, 36, 146));
        Box buttons = new Box(Orientation.HORIZONTAL, 8);
        buttons.setHalign(Align.END);
        Selection[] selection = { null };
        boolean[] finished = { false };
        Button cancel = button(buttons, tr("Cancel"), dialog::close);
        cancel.addCssClass("flat");
        Runnable submit = () -> {
            if (finished[0] || selection[0] != null)
                return;
            selection[0] = new Selection(photo && !asFile.getActive(), text(caption));
            if (!dialog.close())
                selection[0] = null;
        };
        Button send = button(buttons, tr("Send"), submit);
        send.addCssClass("suggested-action");
        EventControllerKey keys = new EventControllerKey();
        keys.setPropagationPhase(PropagationPhase.CAPTURE);
        keys.onKeyPressed((key, code, modifiers) -> {
            if ((key != 0xff0d && key != 0xff8d) || modifiers.contains(ModifierType.SHIFT_MASK)
                    || modifiers.contains(ModifierType.CONTROL_MASK) || modifiers.contains(ModifierType.ALT_MASK))
                return false;
            submit.run();
            return true;
        });
        caption.addController(keys);
        body.append(buttons);
        var toolbar = new ToolbarView();
        toolbar.addTopBar(new HeaderBar());
        var scroll = new ScrolledWindow();
        scroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        scroll.setPropagateNaturalHeight(true);
        scroll.setChild(body);
        toolbar.setContent(scroll);
        dialog.setChild(toolbar);
        dialog.setDefaultWidget(send);
        dialog.onClosed(() -> {
            if (finished[0])
                return;
            finished[0] = true;
            var result = selection[0];
            if (result != null)
                accepted.accept(result);
            else
                cancelled.run();
        });
        dialog.setFocus(caption);
        dialog.present(parent);
    }

    private static Revealer modeReveal() {
        Revealer revealer = new Revealer();
        revealer.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
        return revealer;
    }
}
