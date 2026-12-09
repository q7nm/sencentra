package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.Arrays;

import org.gnome.adw.HeaderBar;
import org.gnome.adw.ToolbarView;
import org.gnome.gdk.Texture;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Picture;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import org.gnome.pango.EllipsizeMode;

import io.github.q7nm.sencentra.app.FileOperations;
import io.github.q7nm.sencentra.gui.AttachmentSize;
import io.github.q7nm.sencentra.gui.widgets.GtkWidgets;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;

final class ImageViewer {

    private final GtkPanels.Panel panel;
    private final FileOperations files;
    private final ConversationMessage message;
    private final Runnable export;
    private final Box root = new Box(Orientation.VERTICAL, 0);
    private final Stack stage = new Stack();
    private final Picture picture = new Picture();
    private final ScrolledWindow scroll = new ScrolledWindow();
    private final Label info = new Label("");
    private final Label feedback = new Label(tr("Loading photo…"));
    private final Button fit = Button.withLabel(tr("Fit")), actual = Button.withLabel("100%");
    private Texture texture;
    private boolean originalSize, exportOnClose;

    ImageViewer(GtkPanels.Panel panel, FileOperations files, ConversationMessage message, Runnable export) {
        this.panel = panel;
        this.files = files;
        this.message = message;
        this.export = export;
    }

    void show() {
        var window = panel.window;
        var dialog = panel.dialog;
        if (dialog == null) {
            window.setTitle(tr("Image preview"));
            window.setDefaultSize(820, 640);
        }
        Box header = new Box(Orientation.HORIZONTAL, 10);
        header.addCssClass("sencentra-viewer-header");
        Box symbol = new Box(Orientation.VERTICAL, 0);
        symbol.addCssClass("sencentra-file-symbol");
        symbol.setSizeRequest(40, 40);
        symbol.setValign(Align.CENTER);
        var imageIcon = SencentraIcons.create(SencentraIcons.Kind.IMAGE, 22);
        imageIcon.setHalign(Align.CENTER);
        imageIcon.setValign(Align.CENTER);
        symbol.append(imageIcon);
        header.append(symbol);
        Box title = new Box(Orientation.VERTICAL, 3);
        title.setHexpand(true);
        Label name = new Label(message.attachment().fileName());
        name.addCssClass("heading");
        name.setHalign(Align.START);
        name.setXalign(0);
        name.setWidthChars(1);
        name.setEllipsize(EllipsizeMode.MIDDLE);
        name.setTooltipText(message.attachment().fileName());
        Label subtitle = new Label(tr("Verified local image"));
        subtitle.addCssClass("dim-label");
        subtitle.setHalign(Align.START);
        title.append(name);
        title.append(subtitle);
        header.append(title);
        if (message.attachment().canExport()) {
            Button save = icon(SencentraIcons.Kind.DOWNLOAD, tr("Save as…"));
            save.onClicked(() -> {
                if (dialog == null) {
                    panel.close();
                    if (panel.closed)
                        export.run();
                } else {
                    exportOnClose = true;
                    if (!dialog.close())
                        exportOnClose = false;
                }
            });
            header.append(save);
        }
        root.append(header);

        stage.addCssClass("sencentra-viewer-stage");
        stage.setMarginStart(12);
        stage.setMarginEnd(12);
        stage.setVexpand(true);
        stage.setHexpand(true);
        stage.setTransitionType(StackTransitionType.CROSSFADE);
        Box waiting = new Box(Orientation.VERTICAL, 12);
        waiting.setValign(Align.CENTER);
        waiting.setHalign(Align.CENTER);
        var previewIcon = SencentraIcons.create(SencentraIcons.Kind.IMAGE, 44);
        previewIcon.setHalign(Align.CENTER);
        waiting.append(previewIcon);
        feedback.addCssClass("dim-label");
        feedback.setWrap(true);
        feedback.setMaxWidthChars(42);
        waiting.append(feedback);
        stage.addNamed(waiting, "waiting");

        picture.setCanShrink(true);
        picture.setHexpand(true);
        picture.setVexpand(true);
        scroll.setHexpand(true);
        scroll.setVexpand(true);
        scroll.setPolicy(PolicyType.NEVER, PolicyType.NEVER);
        scroll.setPropagateNaturalWidth(false);
        scroll.setPropagateNaturalHeight(false);
        scroll.setChild(picture);
        stage.addNamed(scroll, "image");
        stage.setVisibleChildName("waiting");
        root.append(stage);

        Box footer = new Box(Orientation.HORIZONTAL, 6);
        footer.addCssClass("sencentra-viewer-footer");
        info.setHexpand(true);
        GtkWidgets.compactLabel(info);
        info.addCssClass("dim-label");
        footer.append(info);
        for (Button mode : new Button[] { fit, actual }) {
            mode.addCssClass("flat");
            mode.addCssClass("sencentra-viewer-mode");
            mode.setFocusOnClick(false);
            mode.setSensitive(false);
            footer.append(mode);
        }
        fit.setTooltipText(tr("Fit image to window"));
        actual.setTooltipText(tr("Actual preview pixels"));
        fit.onClicked(() -> setMode(false));
        actual.onClicked(() -> setMode(true));
        root.append(footer);
        panel.onDismiss = () -> {
            picture.setPaintable(null);
            texture = null;
            if (exportOnClose)
                export.run();
        };
        if (dialog == null) {
            window.setChild(root);
        } else {
            dialog.setContentHeight(Math.min(640, Math.max(240, window.getHeight() - 48)));
            var toolbar = new ToolbarView();
            toolbar.addTopBar(new HeaderBar());
            toolbar.setContent(root);
            dialog.setChild(toolbar);
        }
        panel.present();
        try {
            files.viewerImage(message.peerId(), message.messageId())
                    .whenComplete((bytes, error) -> GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                        try {
                            if (panel.closed)
                                return false;
                            if (error != null || bytes == null || bytes.length == 0) {
                                failed();
                                return false;
                            }
                            texture = Texture.fromBytes(bytes);
                            fitInitialWindow();
                            picture.setPaintable(texture);
                            UiUpdates.text(info, texture.getWidth() + " × " + texture.getHeight() + " · "
                                    + AttachmentSize.format(message.attachment().size()));
                            fit.setSensitive(true);
                            actual.setSensitive(true);
                            setMode(false);
                            stage.setVisibleChildName("image");
                        } catch (Exception invalid) {
                            failed();
                        } finally {
                            if (bytes != null)
                                Arrays.fill(bytes, (byte) 0);
                        }
                        return false;
                    }));
        } catch (RuntimeException error) {
            failed();
        }
    }

    private void fitInitialWindow() {
        if (panel.dialog != null || panel.window.isMaximized() || panel.window.isFullscreen())
            return;
        if (Math.abs(panel.window.getWidth() - 820) > 32 || Math.abs(panel.window.getHeight() - 640) > 32)
            return;
        double scale = Math.min(796.0 / texture.getWidth(), 540.0 / texture.getHeight());
        int width = Math.max(360, (int) Math.round(texture.getWidth() * scale) + 24);
        int height = Math.max(260, (int) Math.round(texture.getHeight() * scale) + 100);
        panel.window.setDefaultSize(width, height);
    }

    private void failed() {
        texture = null;
        picture.setPaintable(null);
        fit.setSensitive(false);
        actual.setSensitive(false);
        UiUpdates.text(feedback, tr("Image unavailable or could not be verified."));
        stage.setVisibleChildName("waiting");
    }

    private void setMode(boolean actualSize) {
        if (texture == null)
            return;
        originalSize = actualSize;
        picture.setHalign(originalSize ? Align.CENTER : Align.FILL);
        picture.setValign(originalSize ? Align.CENTER : Align.FILL);
        picture.setSizeRequest(originalSize ? texture.getWidth() : -1, originalSize ? texture.getHeight() : -1);
        scroll.setPolicy(originalSize ? PolicyType.AUTOMATIC : PolicyType.NEVER,
                originalSize ? PolicyType.AUTOMATIC : PolicyType.NEVER);
        UiUpdates.css(fit, "sencentra-selected", !originalSize);
        UiUpdates.css(actual, "sencentra-selected", originalSize);
    }

    private static Button icon(SencentraIcons.Kind kind, String tooltip) {
        Button button = new Button();
        button.setChild(SencentraIcons.create(kind, 20));
        button.addCssClass("flat");
        button.setSizeRequest(40, 40);
        button.setValign(Align.CENTER);
        button.setTooltipText(tooltip);
        return button;
    }
}
