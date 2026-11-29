package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.UiUpdates;
import io.github.q7nm.spark.app.FileOperations;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import org.gnome.glib.GLib;
import org.gnome.gtk.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.time.*;
import java.time.format.DateTimeFormatter;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.clear;

final class ChatHistory {
    interface Actions extends AttachmentWidgets.Actions {
        void retry(ConversationMessage message);
        void delete(ConversationMessage message,boolean everyone);
    }
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd MMM HH:mm")
            .withZone(ZoneId.systemDefault());
    private final AtomicBoolean closed;
    private final Actions actions;
    private final FileOperations files;
    private final Box messages = new Box(Orientation.VERTICAL, 8);
    private final Box operationCards = new Box(Orientation.VERTICAL, 4);
    private final Map<String,ProgressBar> operationBars = new LinkedHashMap<>();
    private final ScrolledWindow historyScroll;
    private final Map<String, Box> messageWidgets = new LinkedHashMap<>();
    private final Map<String, AttachmentWidgets> attachmentWidgets = new LinkedHashMap<>();

    private long scrollGeneration;
    private Double pendingScroll;
    private boolean pendingBottom,initialized;
    private String forceBottomPeer,jumpMessage;
    private String lastPeer;
    private int lastOffset;
    private List<ConversationMessage> lastHistory=List.of();

    ChatHistory(AtomicBoolean closed,Actions actions,FileOperations files) {
        this.closed=closed;this.actions=actions;this.files=files;
        historyScroll=new ScrolledWindow();
        historyScroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        historyScroll.setOverlayScrolling(false);
        historyScroll.setVexpand(true);
        Box content = new Box(Orientation.VERTICAL, 8);
        content.append(messages);
        UiUpdates.visible(operationCards,false);
        operationCards.setMarginStart(8);
        operationCards.setMarginEnd(8);
        content.append(operationCards);
        historyScroll.setChild(content);
    }

    ScrolledWindow widget(){return historyScroll;}
    Map<String,Box> messages(){return messageWidgets;}
    boolean scrollPending(){return pendingScroll!=null;}

    void renderOperations(String peer,List<ConversationMessage> history,List<FileOperations.Snapshot> operations) {
        Set<String> transfers = new HashSet<>();
        for (var message : history) if (message.attachment()!=null)
            transfers.add(message.attachment().transferId());
        var visible = operations.stream().filter(operation -> peer!=null && switch(operation.kind()) {
            case OFFER, IMAGE -> peer.equals(operation.target());
            case FORWARD, RETRY, EXPORT, ACCEPT, REJECT, PAUSE, RESUME, CANCEL, REMOVE -> transfers.contains(operation.target());
            default -> false;
        }).toList();
        Set<String> ids = new HashSet<>();
        for (var operation : visible) ids.add(operation.operationId());
        var iterator = operationBars.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry=iterator.next();
            if (!ids.contains(entry.getKey())) {
                operationCards.remove(entry.getValue());
                iterator.remove();
            }
        }
        for (var operation : visible) {
            ProgressBar bar = operationBars.get(operation.operationId());
            if (bar==null) {
                bar=new ProgressBar();
                bar.setShowText(true);
                operationBars.put(operation.operationId(),bar);
                operationCards.append(bar);
            }
            if (operation.determinate() && operation.totalBytes()>0)
                bar.setFraction((double)operation.processedBytes()/operation.totalBytes());
            else bar.pulse();
            bar.setText(operation.kind()+" · "+operation.phase()
                    +(operation.determinate()?" · "+AttachmentWidgets.bytes(operation.processedBytes())
                        +" / "+AttachmentWidgets.bytes(operation.totalBytes()):""));
        }
        UiUpdates.visible(operationCards,!visible.isEmpty());
    }

    void reset() {
        clear(messages);
        messageWidgets.clear();attachmentWidgets.clear();
        pendingScroll=null;scrollGeneration++;
        initialized=false;lastHistory=List.of();forceBottomPeer=null;jumpMessage=null;
    }

    void followNextRender(String peer) {
        forceBottomPeer=peer;
    }

    void jumpOnNextRender(String message){jumpMessage=message;}

    void render(String peer,int offset,List<ConversationMessage> history,String highlight) {
        boolean force=peer!=null && offset==0 && peer.equals(forceBottomPeer);
        if(force || !initialized || !Objects.equals(lastPeer,peer) || lastOffset!=offset || !sameDisplay(history,lastHistory)){
            updateHistory(peer,offset,history,force);
            if(force)forceBottomPeer=null;
            lastPeer=peer;lastOffset=offset;initialized=true;
        }
        lastHistory=List.copyOf(history);
        if(jumpMessage!=null){
            String target=jumpMessage;jumpMessage=null;
            jumpToMessage(target);
        }
        for(var entry:messageWidgets.entrySet()){
            UiUpdates.css(entry.getValue(),"accent",entry.getKey().equals(highlight));
        }
    }

    private void jumpToMessage(String id){
        Box widget=messageWidgets.get(id);
        if(widget==null)return;
        long generation=++scrollGeneration;
        pendingScroll=historyScroll.getVadjustment().getValue();
        pendingBottom=false;
        GLib.timeoutAdd(GLib.PRIORITY_LOW,32,()->{
            if(closed.get()||generation!=scrollGeneration)return false;
            var adjustment=historyScroll.getVadjustment();
            try(var arena=java.lang.foreign.Arena.ofConfined()){
                var bounds=new org.gnome.graphene.Rect(arena);
                if(widget.computeBounds(messages,bounds)){
                    double target=bounds.getY()+(bounds.getHeight()-adjustment.getPageSize())/2;
                    double max=Math.max(adjustment.getLower(),adjustment.getUpper()-adjustment.getPageSize());
                    adjustment.setValue(Math.max(adjustment.getLower(),Math.min(target,max)));
                }
            }finally{pendingScroll=null;}
            return false;
        });
    }

    private void updateHistory(String peer, int offset, List<ConversationMessage> history, boolean force) {
        boolean samePage = initialized && Objects.equals(lastPeer,peer) && lastOffset==offset;
        var adjustment = historyScroll.getVadjustment();
        double position = pendingScroll != null && samePage ? pendingScroll : adjustment.getValue();
        boolean bottom = force || (samePage && pendingScroll != null ? pendingBottom
                : samePage ? adjustment.getUpper() - adjustment.getPageSize() - position <= 24
                : offset == 0);
        String anchorId=null;
        double anchorDelta=0;
        if (samePage && !bottom) {
            try(var arena=java.lang.foreign.Arena.ofConfined()) {
                var bounds=new org.gnome.graphene.Rect(arena);
                for(var item:lastHistory) {
                    var widget=messageWidgets.get(item.messageId());
                    if(widget!=null && widget.computeBounds(messages,bounds) &&
                            bounds.getY()+bounds.getHeight()>position) {
                        anchorId=item.messageId();
                        anchorDelta=position-bounds.getY();
                        break;
                    }
                }
            }
        }
        if (!samePage || history.isEmpty() || messageWidgets.isEmpty()) {
            clear(messages);
            messageWidgets.clear();
        attachmentWidgets.clear();
            if (peer == null) messages.append(new Label("Choose a chat or contact."));
            else if (history.isEmpty()) messages.append(new Label("No messages on this page."));
        }
        if (!history.isEmpty()) {
            var old = new java.util.HashMap<String, ConversationMessage>();
            if (samePage) for (var message : lastHistory) old.put(message.messageId(), message);
            var ids = history.stream().map(message -> java.util.Objects.requireNonNull(message).messageId()).collect(java.util.stream.Collectors.toSet());
            var iterator = messageWidgets.entrySet().iterator();
            while (iterator.hasNext()) {
                var item = iterator.next();
                if (!ids.contains(item.getKey())) {
                    messages.remove(item.getValue());
                    attachmentWidgets.remove(item.getKey());
                    iterator.remove();
                }
            }
            Box previous = null;
            for (var message : history) {
                String id = message.messageId();
                Box widget = messageWidgets.get(id);
                var prior = old.get(id);
                var attachment = attachmentWidgets.get(id);
                if (widget != null && attachment != null && AttachmentWidgets.canUpdateAttachment(prior, message)) {
                    if(prior!=null&&!Objects.equals(prior.attachment(),message.attachment()))attachment.update(message.attachment());
                } else if (widget == null || !sameDisplay(message,prior)) {
                    attachmentWidgets.remove(id);
                    Box replacement = createMessage(message);
                    if (widget != null) messages.remove(widget);
                    messages.insertChildAfter(replacement, previous);
                    messageWidgets.put(id, replacement);
                    widget = replacement;
                }
                if (!Objects.equals(widget.getPrevSibling(), previous)) messages.reorderChildAfter(widget, previous);
                previous = widget;
            }
        }
        pendingScroll = samePage ? position : 0.0;
        pendingBottom = bottom;
        long generation = ++scrollGeneration;
        String anchor=anchorId;
        double delta=anchorDelta;
        GLib.timeoutAdd(GLib.PRIORITY_LOW, 32, () -> {
            if (closed.get() || generation != scrollGeneration || pendingScroll == null) return false;
            var value = historyScroll.getVadjustment();
            double max = Math.max(value.getLower(), value.getUpper() - value.getPageSize());
            double target=pendingScroll;
            if(!pendingBottom && anchor!=null) {
                var widget=messageWidgets.get(anchor);
                if(widget!=null)try(var arena=java.lang.foreign.Arena.ofConfined()) {
                    var bounds=new org.gnome.graphene.Rect(arena);
                    if(widget.computeBounds(messages,bounds))target=bounds.getY()+delta;
                }
            }
            double next=pendingBottom ? max : Math.max(value.getLower(), Math.min(target,max));
            if(Math.abs(value.getValue()-next)>0.5)value.setValue(next);
            pendingScroll = null;
            return false;
        });
    }

    private static boolean sameDisplay(List<ConversationMessage> a,List<ConversationMessage> b){
        if(a.size()!=b.size())return false;
        for(int i=0;i<a.size();i++)if(!sameDisplay(a.get(i),b.get(i)))return false;
        return true;
    }

    private static boolean sameDisplay(ConversationMessage a,ConversationMessage b){
        return b!=null&&Objects.equals(a.messageId(),b.messageId())
                &&Objects.equals(a.peerId(),b.peerId())&&Objects.equals(a.sourceId(),b.sourceId())
                &&Objects.equals(a.text(),b.text())&&a.createdAt()==b.createdAt()
                &&Objects.equals(a.status(),b.status())&&a.outgoing()==b.outgoing()
                &&Objects.equals(a.replyToMessageId(),b.replyToMessageId())&&a.revision()==b.revision()
                &&Objects.equals(a.attachment(),b.attachment())&&a.forwarded()==b.forwarded();
    }

    private Box createMessage(ConversationMessage message) {
        Box bubble = new Box(Orientation.VERTICAL, 3);
        bubble.setHalign(message.outgoing() ? Align.END : Align.START);
        Label text = new Label(message.text() == null ? "" : message.text());
        text.setWrap(true);
        text.setWrapMode(org.gnome.pango.WrapMode.WORD_CHAR);
        text.setMaxWidthChars(56);
        text.setSelectable(true);
        text.setHalign(Align.START);
        if (message.attachment() != null) {
            var attachment = new AttachmentWidgets(message, actions, files);
            attachmentWidgets.put(message.messageId(), attachment);
            bubble.append(attachment.info);
        }
        bubble.append(text);
        Label meta = new Label(TIME.format(Instant.ofEpochMilli(message.createdAt()))
                + (message.outgoing() ? " · " + message.status() : "")
                + (message.edited() ? " · edited" : ""));
        meta.addCssClass("dim-label");
        bubble.append(meta);
        if (message.replyToMessageId() != null) {
            Label reply = new Label("Reply to " + message.replyToMessageId().substring(0, Math.min(12,message.replyToMessageId().length())));
            reply.addCssClass("dim-label");
            bubble.prepend(reply);
        }
        if (message.forwarded()) bubble.prepend(new Label("Forwarded"));
        if (message.attachment() == null) {
            Box buttons = new Box(Orientation.HORIZONTAL, 3);
            actions.addAction(buttons, "Reply", () -> actions.reply(message));
            actions.addAction(buttons, "Forward", () -> { if (actions.available(message)) actions.forward(message); });
            if (message.outgoing()) {
                actions.addAction(buttons, "Edit", () -> actions.edit(message));
                if ("EXPIRED".equals(message.status()))
                    actions.addAction(buttons, "Retry", () -> actions.retry(message));
            }
            actions.addAction(buttons, "Delete locally", () -> actions.delete(message, false));
            if (message.outgoing()) actions.addAction(buttons, "Delete for all", () -> actions.delete(message, true));
            bubble.append(buttons);
        } else {
            bubble.append(attachmentWidgets.get(message.messageId()).actions);
        }
        return bubble;
    }


}
