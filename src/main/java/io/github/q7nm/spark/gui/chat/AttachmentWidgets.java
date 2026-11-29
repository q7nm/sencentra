package io.github.q7nm.spark.gui.chat;
import io.github.q7nm.spark.app.FileOperations;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.messaging.model.FileAttachment;
import org.gnome.gtk.*;
import java.util.Objects;
import static io.github.q7nm.spark.gui.widgets.SparkIcons.Kind.*;
import java.util.function.Supplier;

final class AttachmentWidgets {
        final Box info = new Box(Orientation.VERTICAL, 3);
        final Label name = new Label("");
        final Label state = new Label("");
        final Label pauseOwner = new Label(" ");
        final ProgressBar progress = new ProgressBar();
        final io.github.q7nm.spark.gui.widgets.GtkMotion.Progress progressMotion = new io.github.q7nm.spark.gui.widgets.GtkMotion.Progress(progress);
        final Label local = new Label(" ");
        private final ConversationMessage message;
        private final Actions host;
        private final FileOperations files;
        FileAttachment file;

        AttachmentWidgets(ConversationMessage message, Actions host, FileOperations files) {
            this.message=message;this.host=host;this.files=files;
            name.setWrap(true);
            name.setWrapMode(org.gnome.pango.WrapMode.WORD_CHAR);
            name.setMaxWidthChars(56);
            state.setWrap(true);state.addCssClass("dim-label");state.addCssClass("caption");
            name.addCssClass("heading");
            pauseOwner.setWrap(true);
            local.setWrap(true);
            progress.setShowText(true);
            info.append(name);
            info.append(state);
            info.append(pauseOwner);
            info.append(progress);
            info.append(local);

            update(message.attachment());
        }

        void update(FileAttachment next) {
            file = next;
            name.setText("File: " + file.fileName());
            state.setText(switch(file.phase()){
                case PENDING -> file.outgoing()?"Waiting for acceptance":"Waiting for your acceptance";
                case TRANSFERRING -> "Transferring";
                case PAUSED -> "Paused";
                case VERIFYING -> "Awaiting verification";
                case DELIVERED -> "Verified delivery";
                case REJECTED -> "Rejected";
                case CANCELLED -> "Cancelled";
                case EXPIRED -> "Expired";
            }+" · "+bytes(file.size()));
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
            pauseOwner.setVisible(file.phase()==FileAttachment.Phase.PAUSED);
            local.setVisible(file.exported()||file.delivered()&&!file.localCopyAvailable());
            progress.setVisible(file.phase()==FileAttachment.Phase.TRANSFERRING||file.phase()==FileAttachment.Phase.PAUSED
                    ||file.phase()==FileAttachment.Phase.VERIFYING);

        }

    void populateMenu(MessageMenu.Items items){
        String id=file.transferId();
        if(file.canDecide()){
            items.add(CHECK,"Accept file",()->{if(file.canDecide())host.fileAction(()->files.decide(id,true),"File accepted.");});
            items.add(CLOSE,"Reject file",()->{if(file.canDecide())host.confirmFile("Reject this file?",()->files.decide(id,false),"File rejected.");});
        }
        if(file.canResume())items.add(PLAY,"Resume",()->{if(file.canResume())host.fileAction(()->files.resume(id),"Local pause released.");});
        else if(file.canPause())items.add(PAUSE,"Pause",()->{if(file.canPause())host.fileAction(()->files.pause(id),"Transfer paused locally.");});
        if(file.canCancel())items.add(CLOSE,"Cancel transfer",()->{if(file.canCancel())host.confirmFile("Cancel this transfer?",()->files.cancel(id),"Transfer cancelled.");});
        if(GtkPanels.previewable(file))items.add(IMAGE,"Preview",()->{if(GtkPanels.previewable(file))host.preview(currentMessage());});
        if(file.canExport())items.add(DOWNLOAD,"Save as…",()->{if(file.canExport())host.export(currentMessage());});
        if(file.localCopyAvailable()&&(file.outgoing()||file.delivered()))
            items.add(FORWARD,"Forward",()->{if(file.localCopyAvailable()&&(file.outgoing()||file.delivered()))host.forward(currentMessage());});
        if(file.outgoing()&&"EXPIRED".equals(file.state())&&file.localCopyAvailable())
            items.add(RETRY,"Retry",()->{if("EXPIRED".equals(file.state())&&file.localCopyAvailable())host.fileAction(()->files.retry(message.peerId(),id),"New file offer queued.");});
        if(file.delivered()&&file.localCopyAvailable())items.add(TRASH,"Remove copy",()->{
            if(file.delivered()&&file.localCopyAvailable())host.confirmFile("Remove the local stored copy? Exported files and history are retained.",
                    ()->files.remove(id),"Local copy removed.");
        });
    }

    private ConversationMessage currentMessage(){
        return new ConversationMessage(message.messageId(),message.peerId(),message.sourceId(),message.text(),
                message.createdAt(),message.status(),message.outgoing(),message.unread(),message.replyToMessageId(),
                message.revision(),file,message.forwarded());
    }

    interface Actions {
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
