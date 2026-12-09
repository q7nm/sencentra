package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.CHECK;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.CLOCK;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.CLOSE;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.DELIVERY_ERROR;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.DOCUMENT;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.DOWNLOAD;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.FORWARD;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.IMAGE;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.PAUSE;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.PLAY;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.RETRY;
import static io.github.q7nm.sencentra.gui.widgets.SencentraIcons.Kind.TRASH;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.Objects;
import java.util.function.Supplier;

import org.gnome.gdk.Texture;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Picture;
import org.gnome.gtk.ProgressBar;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import org.gnome.gtk.Widget;
import org.gnome.pango.EllipsizeMode;
import org.gnome.pango.WrapMode;

import io.github.q7nm.sencentra.app.FileOperations;
import io.github.q7nm.sencentra.gui.AttachmentSize;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.messaging.model.FileAttachment;

final class AttachmentWidgets {

    final Box info = new Box(Orientation.VERTICAL, 5);
    private final Button card = new Button();
    private final Button photo = new Button();
    private final Stack photoContent = new Stack();
    private final Picture picture = new Picture();
    private Texture shown;
    private final Stack symbols = new Stack();
    private Runnable menuAction = () -> {
    };
    final Label name = new Label("");
    final Label state = new Label("");
    final Label pauseOwner = new Label(" ");
    final ProgressBar progress = new ProgressBar();
    final Label local = new Label(" ");
    private ConversationMessage message;
    private final Actions host;
    private final FileOperations files;
    FileAttachment file;

    AttachmentWidgets(ConversationMessage message, Actions host, FileOperations files) {
        this.message = message;
        this.host = host;
        this.files = files;
        card.addCssClass("sencentra-file-card");
        card.addCssClass("card");
        card.setHalign(Align.FILL);
        card.setFocusOnClick(false);
        if (message.attachment().photo()) {
            photo.addCssClass("sencentra-photo-card");
            photo.addCssClass("card");
            photo.setFocusOnClick(false);
            photo.setHalign(Align.FILL);
            photo.setTooltipText(tr("Open photo"));
            picture.setCanShrink(true);
            picture.setSizeRequest(244, 244);
            Label loading = new Label(tr("Loading photo…"));
            loading.addCssClass("dim-label");
            loading.setSizeRequest(244, 244);
            photoContent.onMap(() -> {
                int size = photoContent.getRoot() instanceof Widget root && root.hasCssClass("sencentra-compact") ? 216
                        : 244;
                picture.setSizeRequest(size, size);
                loading.setSizeRequest(size, size);
            });
            photoContent.setTransitionType(StackTransitionType.CROSSFADE);
            photoContent.addNamed(loading, "loading");
            photoContent.addNamed(picture, "image");
            photoContent.setVisibleChildName("loading");
            photo.setChild(photoContent);
            photo.setVisible(false);
            photo.onClicked(() -> {
                if (host.available(currentMessage()) && photoEligible())
                    host.preview(currentMessage());
            });
            info.append(photo);
        }
        Box row = new Box(Orientation.HORIZONTAL, 10);
        Box symbol = new Box(Orientation.VERTICAL, 0);
        symbol.addCssClass("sencentra-file-symbol");
        symbol.setSizeRequest(42, 42);
        symbol.setHalign(Align.CENTER);
        symbol.setValign(Align.CENTER);
        symbols.setHalign(Align.CENTER);
        symbols.setValign(Align.CENTER);
        symbols.setVexpand(true);
        symbols.setTransitionType(StackTransitionType.CROSSFADE);
        for (SencentraIcons.Kind kind : new SencentraIcons.Kind[] { DOCUMENT, DOWNLOAD, PAUSE, PLAY, CLOCK, IMAGE,
                CLOSE, DELIVERY_ERROR }) {
            var icon = SencentraIcons.create(kind, 23);
            icon.setHalign(Align.CENTER);
            icon.setValign(Align.CENTER);
            symbols.addNamed(icon, kind.name());
        }
        symbol.append(symbols);
        row.append(symbol);
        Box details = new Box(Orientation.VERTICAL, 3);
        details.setHexpand(true);
        details.setValign(Align.CENTER);
        name.setHalign(Align.START);
        name.setXalign(0);
        name.setEllipsize(EllipsizeMode.MIDDLE);
        name.setMaxWidthChars(38);
        name.addCssClass("heading");
        for (Label label : new Label[] { state, pauseOwner, local }) {
            label.setHalign(Align.START);
            label.setXalign(0);
            label.setWrap(true);
            label.setWrapMode(WrapMode.WORD_CHAR);
            label.setMaxWidthChars(38);
            label.addCssClass("dim-label");
            label.addCssClass("caption");
        }
        progress.setShowText(true);
        progress.setHexpand(true);
        details.append(name);
        details.append(state);
        details.append(pauseOwner);
        details.append(progress);
        details.append(local);
        row.append(details);
        card.setChild(row);
        card.onClicked(this::activate);
        info.append(card);
        update(message.attachment());
    }

    void updateMessage(ConversationMessage next) {
        message = next;
        if (!Objects.equals(file, next.attachment()))
            update(next.attachment());
    }

    void update(FileAttachment next) {
        boolean previouslyEligible = file != null && photoEligible();
        file = next;
        UiUpdates.text(name, file.fileName());
        UiUpdates.text(state, switch (file.phase()) {
            case PENDING -> file.canDecide() ? tr("Click to accept") : tr("Waiting for acceptance");
            case TRANSFERRING -> tr("Transferring");
            case PAUSED -> tr("Paused");
            case VERIFYING -> tr("Awaiting verification");
            case DELIVERED -> tr("Verified delivery");
            case REJECTED -> tr("Rejected");
            case CANCELLED -> tr("Cancelled");
            case EXPIRED -> tr("Expired");
        } + " · " + AttachmentSize.format(file.size()));
        SencentraIcons.Kind kind = primaryIcon();
        if (!kind.name().equals(symbols.getVisibleChildName()))
            symbols.setVisibleChildName(kind.name());
        UiUpdates.tooltip(card, file.fileName() + " · " + primaryLabel());
        pauseOwner.setText(file.phase() != FileAttachment.Phase.PAUSED ? " "
                : file.localPaused() && file.remotePaused() ? tr("Paused by both sides")
                        : file.localPaused() ? tr("Paused by you") : tr("Paused by the other peer"));
        double fraction = file.size() == 0 ? 0 : (double) file.confirmedBytes() / file.size();
        progress.setFraction(file.delivered() ? 1 : Math.max(0, Math.min(0.99, fraction)));
        progress.setText(file.delivered() ? tr("Verified delivery · ") + AttachmentSize.format(file.size())
                : file.phase() == FileAttachment.Phase.VERIFYING ? tr("Awaiting verification")
                        : AttachmentSize.format(file.confirmedBytes()) + " / " + AttachmentSize.format(file.size()));
        local.setText(file.delivered() && !file.localCopyAvailable() ? tr("Local copy unavailable")
                : file.exported() ? tr("Saved previously") : " ");
        UiUpdates.visible(pauseOwner, file.phase() == FileAttachment.Phase.PAUSED);
        UiUpdates.visible(local, file.exported() || file.delivered() && !file.localCopyAvailable());
        UiUpdates.visible(progress, file.phase() == FileAttachment.Phase.TRANSFERRING
                || file.phase() == FileAttachment.Phase.PAUSED || file.phase() == FileAttachment.Phase.VERIFYING);
        if (!photoEligible()) {
            releasePhoto();
            UiUpdates.visible(photo, false);
            UiUpdates.visible(card, true);
        } else {
            if (!previouslyEligible) {
                photoContent.setVisibleChildName("loading");
                UiUpdates.visible(photo, true);
            }
            UiUpdates.visible(card, !photo.getVisible() || !file.delivered());
        }
    }

    boolean photoEligible() {
        return file.photo() && GtkPanels.previewable(file);
    }

    void displayPhoto(PhotoCache cache, boolean visible) {
        if (!photoEligible())
            return;
        if (!visible) {
            releasePhoto();
            return;
        }
        var texture = cache.get(file.transferId());
        boolean failed = texture == null && cache.failed(file.transferId());
        UiUpdates.visible(photo, !failed);
        UiUpdates.visible(card, failed || !file.delivered());
        if (failed) {
            releasePhoto();
            return;
        }
        if (texture != null) {
            if (!Objects.equals(shown, texture)) {
                picture.setPaintable(texture);
                shown = texture;
            }
            if (!"image".equals(photoContent.getVisibleChildName()))
                photoContent.setVisibleChildName("image");
        } else {
            if (!"loading".equals(photoContent.getVisibleChildName()))
                photoContent.setVisibleChildName("loading");
            cache.request(message.peerId(), file.transferId());
        }
    }

    void releasePhoto() {
        if (shown != null) {
            picture.setPaintable(null);
            shown = null;
        }
    }

    void onMenu(Runnable action) {
        menuAction = Objects.requireNonNull(action);
    }

    private SencentraIcons.Kind primaryIcon() {
        if (file.canDecide() || file.canExport())
            return DOWNLOAD;
        if (file.canResume())
            return PLAY;
        if (file.phase() == FileAttachment.Phase.TRANSFERRING && file.canPause())
            return PAUSE;
        if (GtkPanels.previewable(file))
            return IMAGE;
        return switch (file.phase()) {
            case PENDING, VERIFYING, PAUSED -> CLOCK;
            case REJECTED, CANCELLED -> CLOSE;
            case EXPIRED -> DELIVERY_ERROR;
            default -> DOCUMENT;
        };
    }

    private String primaryLabel() {
        if (file.canDecide())
            return tr("Accept file");
        if (file.canResume())
            return tr("Resume transfer");
        if (file.phase() == FileAttachment.Phase.TRANSFERRING && file.canPause())
            return tr("Pause transfer");
        if (file.canExport())
            return tr("Save as…");
        if (GtkPanels.previewable(file))
            return tr("Preview");
        return tr("File actions");
    }

    private void activate() {
        ConversationMessage current = currentMessage();
        if (!host.available(current))
            return;
        String id = file.transferId();
        if (file.canDecide())
            host.fileAction(() -> files.decide(id, true), tr("File accepted."));
        else if (file.canResume())
            host.fileAction(() -> files.resume(id), tr("Local pause released."));
        else if (file.phase() == FileAttachment.Phase.TRANSFERRING && file.canPause())
            host.fileAction(() -> files.pause(id), tr("Transfer paused locally."));
        else if (file.canExport())
            host.export(current);
        else if (GtkPanels.previewable(file))
            host.preview(current);
        else
            menuAction.run();
    }

    void populateMenu(MessageMenu.Items items) {
        String id = file.transferId();
        if (file.canDecide()) {
            items.add(CHECK, tr("Accept file"), () -> {
                if (file.canDecide())
                    host.fileAction(() -> files.decide(id, true), tr("File accepted."));
            });
            items.add(CLOSE, tr("Reject file"), () -> {
                if (file.canDecide())
                    host.confirmFile(tr("Reject this file?"), () -> files.decide(id, false), tr("File rejected."));
            });
        }
        if (file.canResume())
            items.add(PLAY, tr("Resume"), () -> {
                if (file.canResume())
                    host.fileAction(() -> files.resume(id), tr("Local pause released."));
            });
        else if (file.canPause())
            items.add(PAUSE, tr("Pause"), () -> {
                if (file.canPause())
                    host.fileAction(() -> files.pause(id), tr("Transfer paused locally."));
            });
        if (file.canCancel())
            items.add(CLOSE, tr("Cancel transfer"), () -> {
                if (file.canCancel())
                    host.confirmFile(tr("Cancel this transfer?"), () -> files.cancel(id), tr("Transfer cancelled."));
            });
        if (GtkPanels.previewable(file))
            items.add(IMAGE, tr("Preview"), () -> {
                if (GtkPanels.previewable(file))
                    host.preview(currentMessage());
            });
        if (file.canExport())
            items.add(DOWNLOAD, tr("Save as…"), () -> {
                if (file.canExport())
                    host.export(currentMessage());
            });
        if (file.localCopyAvailable() && (file.outgoing() || file.delivered()))
            items.add(FORWARD, tr("Forward"), () -> {
                if (file.localCopyAvailable() && (file.outgoing() || file.delivered()))
                    host.forward(currentMessage());
            });
        if (file.outgoing() && "EXPIRED".equals(file.state()) && file.localCopyAvailable())
            items.add(RETRY, tr("Retry"), () -> {
                if ("EXPIRED".equals(file.state()) && file.localCopyAvailable())
                    host.fileAction(() -> files.retry(message.peerId(), id), tr("New file offer queued."));
            });
        if (file.delivered() && file.localCopyAvailable())
            items.add(TRASH, tr("Remove copy"), () -> {
                if (file.delivered() && file.localCopyAvailable())
                    host.confirmFile(tr("Remove the local stored copy? Exported files and history are retained."),
                            () -> files.remove(id), tr("Local copy removed."));
            });
    }

    private ConversationMessage currentMessage() {
        return new ConversationMessage(message.messageId(), message.peerId(), message.sourceId(), message.text(),
                message.createdAt(), message.status(), message.outgoing(), message.unread(), message.replyToMessageId(),
                message.revision(), file, message.forwarded());
    }

    interface Actions {

        boolean available(ConversationMessage message);

        void reply(ConversationMessage message);

        void edit(ConversationMessage message);

        void forward(ConversationMessage message);

        void preview(ConversationMessage message);

        void export(ConversationMessage message);

        void fileAction(Supplier<? extends FileOperations.Operation<?>> operation, String text);

        void confirmFile(String prompt, Supplier<? extends FileOperations.Operation<?>> operation, String text);
    }
}
