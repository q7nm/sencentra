package io.github.q7nm.spark.gui.chat;
import io.github.q7nm.spark.app.FileOperations;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.messaging.model.FileAttachment;
import org.gnome.gtk.*;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

final class AttachmentWidgets {
        final Box info = new Box(Orientation.VERTICAL, 3);
        final Box actions = new Box(Orientation.HORIZONTAL, 3);
        final Label name = new Label("");
        final Label state = new Label("");
        final Label pauseOwner = new Label(" ");
        final ProgressBar progress = new ProgressBar();
        final io.github.q7nm.spark.gui.widgets.GtkMotion.Progress progressMotion = new io.github.q7nm.spark.gui.widgets.GtkMotion.Progress(progress);
        final Label local = new Label(" ");
        final Button accept = Button.withLabel("Accept");
        final Button reject = Button.withLabel("Reject");
        final Button toggle = Button.withLabel("Pause");
        final Button cancel = Button.withLabel("Cancel transfer");
        final Button export = Button.withLabel("Save as…");
        final Button remove = Button.withLabel("Remove copy");
        final Button retry = Button.withLabel("Retry");
        final Button forward = Button.withLabel("Forward");
        final Button previewImage = Button.withLabel("Preview");
        FileAttachment file;

        AttachmentWidgets(ConversationMessage message, Actions host, FileOperations files) {
            String id = message.attachment().transferId();
            name.setWrap(true);
            name.setWrapMode(org.gnome.pango.WrapMode.WORD_CHAR);
            name.setMaxWidthChars(56);
            state.setWrap(true);
            pauseOwner.setWrap(true);
            local.setWrap(true);
            progress.setShowText(true);
            info.append(name);
            info.append(state);
            info.append(pauseOwner);
            info.append(progress);
            info.append(local);

            host.addAction(actions, "Reply", () -> host.reply(message));
            if (message.outgoing()) host.addAction(actions, "Edit caption", () -> host.edit(message));
            for (Button button : List.of(accept, reject, toggle, cancel, export, remove, retry, forward, previewImage)) actions.append(button);
            forward.onClicked(() -> {
                if (host.available(message) && file.localCopyAvailable()) host.forward(message);
            });
            previewImage.onClicked(() -> {
                if (host.available(message) && GtkPanels.previewable(file)) host.preview(message);
            });
            accept.onClicked(() -> { if (file.canDecide()) host.fileAction(() -> files.decide(id, true), "File accepted."); });
            reject.onClicked(() -> { if (file.canDecide()) host.confirmFile("Reject this file?", () -> files.decide(id, false), "File rejected."); });
            toggle.onClicked(() -> {
                if (file.canResume()) host.fileAction(() -> files.resume(id), "Local pause released.");
                else if (file.canPause()) host.fileAction(() -> files.pause(id), "Transfer paused locally.");
            });
            cancel.onClicked(() -> { if (file.canCancel()) host.confirmFile("Cancel this transfer?", () -> files.cancel(id), "Transfer cancelled."); });
            export.onClicked(() -> {
                if (file.canExport()) host.export(new ConversationMessage(message.messageId(), message.peerId(),
                        message.sourceId(), message.text(), message.createdAt(), message.status(), message.outgoing(),
                        message.unread(), message.replyToMessageId(), message.revision(), file, message.forwarded()));
            });
            remove.onClicked(() -> { if (file.delivered() && file.localCopyAvailable())
                host.confirmFile("Remove the local stored copy? Exported files and history are retained.",
                        () -> files.remove(id), "Local copy removed."); });
            retry.onClicked(() -> { if (file.outgoing() && "EXPIRED".equals(file.state()) && file.localCopyAvailable())
                host.fileAction(() -> files.retry(message.peerId(), id), "New file offer queued."); });
            toggle.setSizeRequest(92, -1);
            update(message.attachment());
        }

        void update(FileAttachment next) {
            file = next;
            name.setText("File: " + file.fileName());
            state.setText(file.phase().toString());
            pauseOwner.setText(file.phase() != FileAttachment.Phase.PAUSED ? " "
                    : file.localPaused() && file.remotePaused() ? "Paused by both sides"
                    : file.localPaused() ? "Paused by you" : "Paused by the other peer");
            double fraction = file.size() == 0 ? 0 : (double) file.confirmedBytes() / file.size();
            progressMotion.set(file.delivered() ? 1 : Math.min(0.99, fraction));
            progress.setText(file.delivered() ? "Verified delivery · " + bytes(file.size())
                    : file.phase() == FileAttachment.Phase.VERIFYING ? "Awaiting verification"
                    : bytes(file.confirmedBytes()) + " / " + bytes(file.size()));
            local.setText(file.delivered() && !file.localCopyAvailable() ? "Local copy unavailable"
                    : file.exported() ? "Saved previously" : " ");
            accept.setVisible(file.canDecide());
            reject.setVisible(file.canDecide());
            toggle.setVisible(file.canPause() || file.canResume());
            toggle.setLabel(file.localPaused() ? "Resume" : "Pause");
            cancel.setVisible(file.canCancel());
            export.setVisible(file.canExport());
            remove.setVisible(file.delivered() && file.localCopyAvailable());
            retry.setVisible(file.outgoing() && "EXPIRED".equals(file.state()) && file.localCopyAvailable());
            forward.setVisible(file.localCopyAvailable() && (file.outgoing() || file.delivered()));
            previewImage.setVisible(GtkPanels.previewable(file));
        }

    interface Actions {
        void addAction(Box box,String label,Runnable action);
        boolean available(ConversationMessage message);
        void reply(ConversationMessage message);
        void edit(ConversationMessage message);
        void forward(ConversationMessage message);
        void preview(ConversationMessage message);
        void export(ConversationMessage message);
        void fileAction(Supplier<? extends FileOperations.Operation<?>> operation,String text);
        void confirmFile(String prompt,Supplier<? extends FileOperations.Operation<?>> operation,String text);
    }
    static String bytes(long value) {
        if (value < 1024) return value + " B";
        if (value < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KiB", value / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.1f MiB", value / (1024.0 * 1024));
    }


    static boolean canUpdateAttachment(ConversationMessage old, ConversationMessage next) {
        return old != null && old.attachment() != null && next.attachment() != null
                && old.messageId().equals(next.messageId())
                && Objects.equals(old.text(), next.text()) && Objects.equals(old.status(), next.status())
                && old.revision() == next.revision() && old.outgoing() == next.outgoing()
                && old.forwarded() == next.forwarded()
                && Objects.equals(old.replyToMessageId(), next.replyToMessageId())
                && old.attachment().transferId().equals(next.attachment().transferId());
    }


}
