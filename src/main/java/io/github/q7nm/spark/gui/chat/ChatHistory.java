package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.UiUpdates;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import io.github.q7nm.spark.app.FileOperations;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import org.gnome.glib.GLib;
import org.gnome.gdk.ModifierType;
import org.gnome.graphene.Rect;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.EventControllerKey;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Overlay;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.ProgressBar;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.ScrolledWindow;
import java.lang.foreign.Arena;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.clear;

final class ChatHistory {
    interface Actions extends AttachmentWidgets.Actions {
        void retry(ConversationMessage message);
        void delete(ConversationMessage message);
        void jumpToReply(ConversationMessage message);
    }
    private final AtomicBoolean closed;
    private final Actions actions;
    private final FileOperations files;
    private final PhotoCache photos;
    private final Box messages = new Box(Orientation.VERTICAL, 4);
    private final Box content=new Box(Orientation.VERTICAL,8);
    private final Map<String,RowBinding> rows=new LinkedHashMap<>();
    private final Box operationCards = new Box(Orientation.VERTICAL, 4);
    private final Map<String,ProgressBar> operationBars = new LinkedHashMap<>();
    private final ScrolledWindow historyScroll;
    private final Overlay panel=new Overlay();
    private final Button latest=new Button();

    private long scrollGeneration;
    private Double pendingScroll;
    private boolean pendingBottom,initialized;
    private String forceBottomPeer,jumpMessage;
    private String lastPeer,unreadBoundary;
    private List<ConversationMessage> lastHistory=List.of();
    private Map<String,ConversationMessage> lastReferences=Map.of();

    ChatHistory(AtomicBoolean closed,Actions actions,FileOperations files) {
        this.closed=closed;this.actions=actions;this.files=files;
        photos=new PhotoCache(files,closed);
        historyScroll=new ScrolledWindow();
        historyScroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        historyScroll.setOverlayScrolling(false);
        historyScroll.setVexpand(true);
        historyScroll.addCssClass("spark-chat-history");
        messages.setMarginStart(14);messages.setMarginEnd(14);
        messages.setMarginTop(12);messages.setMarginBottom(12);
        content.setVexpand(true);
        messages.setVexpand(true);messages.setValign(Align.END);
        content.append(messages);
        UiUpdates.visible(operationCards,false);
        operationCards.setMarginStart(8);
        operationCards.setMarginEnd(8);
        content.append(operationCards);
        historyScroll.setChild(content);
        EventControllerKey arrows=new EventControllerKey();
        arrows.setPropagationPhase(PropagationPhase.CAPTURE);
        arrows.onKeyPressed((key,code,modifiers)->{
            if(key!=0xff52&&key!=0xff54)return false;
            if(modifiers.contains(ModifierType.SHIFT_MASK)||
                    modifiers.contains(ModifierType.CONTROL_MASK)||
                    modifiers.contains(ModifierType.ALT_MASK)||
                    menuOpen())return false;
            var value=historyScroll.getVadjustment();
            double max=Math.max(value.getLower(),value.getUpper()-value.getPageSize());
            value.setValue(Math.max(value.getLower(),Math.min(max,value.getValue()+(key==0xff52?-48:48))));
            return true;
        });
        historyScroll.addController(arrows);
        panel.setVexpand(true);panel.setChild(historyScroll);
        latest.addCssClass("spark-chat-latest");
        latest.setChild(SparkIcons.create(SparkIcons.Kind.DOWN));
        latest.setTooltipText("Go to latest message");
        latest.setHalign(Align.END);latest.setValign(Align.END);
        latest.setMarginEnd(18);latest.setMarginBottom(18);
        latest.setSizeRequest(42,42);latest.setFocusOnClick(false);
        latest.setVisible(false);panel.addOverlay(latest);panel.setMeasureOverlay(latest,false);
    }

    Overlay panel(){return panel;}
    void latestAction(Runnable action){latest.onClicked(action::run);}
    boolean nearTop(){
        var value=historyScroll.getVadjustment();
        return historyScroll.getMapped()&&value.getPageSize()>0&&value.getValue()-value.getLower()<=160;
    }
    boolean nearBottom(){
        var value=historyScroll.getVadjustment();
        return historyScroll.getMapped()&&value.getPageSize()>0&&value.getUpper()-value.getPageSize()-value.getValue()<=160;
    }
    void updateLatest(boolean selected,boolean newer){
        var value=historyScroll.getVadjustment();
        boolean show=selected&&initialized&&(newer||value.getUpper()-value.getPageSize()-value.getValue()>100);
        boolean wasVisible=latest.getVisible();
        UiUpdates.visible(latest,show);
        if(show&&!wasVisible)GtkMotion.fadeIn(latest,GtkMotion.SHORT);
    }

    ScrolledWindow widget(){return historyScroll;}
    Box content(){return content;}
    Map<String,Box> messages(){
        Map<String,Box> visible=new LinkedHashMap<>();
        rows.forEach((id,binding)->visible.put(id,binding.bubble.bubble));
        return visible;
    }
    boolean scrollPending(){return pendingScroll!=null;}
    boolean ready(String peer){return initialized&&Objects.equals(lastPeer,peer);}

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
        clearPhotos();
        clearMessages();
        pendingScroll=null;scrollGeneration++;
        initialized=false;lastHistory=List.of();lastReferences=Map.of();forceBottomPeer=null;jumpMessage=null;unreadBoundary=null;
        UiUpdates.visible(latest,false);
    }

    boolean followingLatest(String peer){return peer!=null&&peer.equals(forceBottomPeer);}

    void followNextRender(String peer) {
        forceBottomPeer=peer;
        jumpMessage=null;
    }

    void jumpOnNextRender(String message){
        jumpMessage=message;
        forceBottomPeer=null;
    }

    void updatePhotos(){
        if(closed.get()||!initialized||!historyScroll.getMapped()||scrollPending())return;
        var adjustment=historyScroll.getVadjustment();
        double top=adjustment.getValue()-adjustment.getLower(),height=adjustment.getPageSize();
        if(height<=0)return;
        try(var arena=Arena.ofConfined()){
            var bounds=new Rect(arena);
            for(RowBinding binding:rows.values()){
                AttachmentWidgets attachment=binding.attachment;
                if(attachment==null||!attachment.photoEligible())continue;
                MessageBubble bubble=binding.bubble;
                boolean visible=bubble.bubble.getMapped()&&bubble.bubble.computeBounds(content,bounds)
                        &&bounds.getY()+bounds.getHeight()>=top-160&&bounds.getY()<=top+height+160;
                attachment.displayPhoto(photos,visible);
            }
        }
    }

    void clearPhotos(){
        photos.clear();
        for(RowBinding binding:rows.values())binding.releasePhoto();
    }

    void render(String peer,List<ConversationMessage> history,Map<String,ConversationMessage> references,String highlight,boolean preserve) {
        boolean force=peer!=null&&peer.equals(forceBottomPeer);
        boolean newConversation=!initialized||!Objects.equals(lastPeer,peer);
        String firstUnread=history.stream().filter(item->!item.outgoing()&&item.unread())
                .map(item->Objects.requireNonNull(item).messageId()).findFirst().orElse(null);
        boolean boundaryChanged=!Objects.equals(unreadBoundary,firstUnread);
        unreadBoundary=firstUnread;
        if(!force&&!newConversation&&!boundaryChanged&&sameLayout(history,lastHistory)&&lastReferences.equals(references)){
            updateMetadata(history);
        }else{
            updateHistory(peer,history,references,force,boundaryChanged&&!newConversation,preserve);
            if(force)forceBottomPeer=null;
            lastPeer=peer;initialized=true;
        }
        if(newConversation&&!force&&jumpMessage==null&&firstUnread!=null)jumpMessage=firstUnread;
        lastHistory=List.copyOf(history);
        lastReferences=references;
        Set<String> eligible=new HashSet<>();
        for(RowBinding binding:rows.values()){
            AttachmentWidgets attachment=binding.attachment;
            if(attachment!=null&&attachment.photoEligible())eligible.add(attachment.photoId());
        }
        photos.retain(eligible);
        if(jumpMessage!=null){
            String target=jumpMessage;jumpMessage=null;
            jumpToMessage(target);
        }
        for(var entry:rows.entrySet())entry.getValue().bubble.highlight(entry.getKey().equals(highlight));
    }

    private void jumpToMessage(String id){
        RowBinding item=rows.get(id);
        if(item==null)return;
        Box widget=item.bubble.bubble;
        long generation=++scrollGeneration;
        pendingScroll=historyScroll.getVadjustment().getValue();
        pendingBottom=false;
        GLib.timeoutAdd(GLib.PRIORITY_LOW,32,()->{
            if(closed.get()||generation!=scrollGeneration)return false;
            var adjustment=historyScroll.getVadjustment();
            try(var arena=Arena.ofConfined()){
                var bounds=new Rect(arena);
                if(widget.computeBounds(content,bounds)){
                    double target=bounds.getY()+(bounds.getHeight()-adjustment.getPageSize())/2;
                    double max=Math.max(adjustment.getLower(),adjustment.getUpper()-adjustment.getPageSize());
                    adjustment.setValue(Math.max(adjustment.getLower(),Math.min(target,max)));
                }
            }finally{pendingScroll=null;}
            return false;
        });
    }

    private void updateHistory(String peer,List<ConversationMessage> history,Map<String,ConversationMessage> references,boolean force,boolean animateBoundary,boolean preserve) {
        boolean samePage = initialized && Objects.equals(lastPeer,peer);
        var adjustment = historyScroll.getVadjustment();
        double position = pendingScroll != null && samePage ? pendingScroll : adjustment.getValue();
        boolean bottom = force || (!preserve && (samePage && pendingScroll != null ? pendingBottom
                : samePage ? adjustment.getUpper() - adjustment.getPageSize() - position <= 24
                : true));
        String anchorId=null;
        double anchorDelta=0;
        if (samePage && !bottom) {
            try(var arena=Arena.ofConfined()) {
                var bounds=new Rect(arena);
                for(var item:lastHistory) {
                    var existing=rows.get(item.messageId());
                    var widget=existing==null?null:existing.bubble.bubble;
                    if(widget!=null && widget.computeBounds(content,bounds) &&
                            bounds.getY()+bounds.getHeight()>position) {
                        anchorId=item.messageId();
                        anchorDelta=position-bounds.getY();
                        break;
                    }
                }
            }
        }
        Align alignment=history.isEmpty()?Align.CENTER:Align.END;
        if(messages.getValign()!=alignment)messages.setValign(alignment);
        if (!samePage || history.isEmpty() || rows.isEmpty()) {
            clearMessages();
            if (peer == null || history.isEmpty()) {
                Label empty=new Label(peer==null?"Select a conversation":"No messages yet");
                empty.addCssClass("dim-label");empty.setHalign(Align.CENTER);empty.setMarginTop(32);
                messages.append(empty);
            }
        }
        if (!history.isEmpty()) {
            var old = new HashMap<String, ConversationMessage>();
            if (samePage) for (var message : lastHistory) old.put(message.messageId(), message);
            var ids = history.stream().map(message -> Objects.requireNonNull(message).messageId()).collect(Collectors.toSet());
            var iterator = rows.entrySet().iterator();
            while (iterator.hasNext()) {
                var item = iterator.next();
                if (!ids.contains(item.getKey())) {
                    var binding=item.getValue();
                    binding.dispose();
                    messages.remove(binding.widget());
                    iterator.remove();
                }
            }
            Box previous = null;
            ConversationMessage preceding=null;
            Map<String,ConversationMessage> byId=new HashMap<>(references);
            for(var item:history)byId.put(item.messageId(),item);
            for (var message : history) {
                String id = message.messageId();
                RowBinding binding=rows.get(id);
                var prior=old.get(id);
                if(binding!=null&&canReuse(prior,message)){
                    binding.update(message);
                }else{
                    if(binding!=null){
                        binding.dispose();
                        messages.remove(binding.widget());
                    }
                    binding=new RowBinding(message,actions,files);
                    rows.put(id,binding);
                    messages.insertChildAfter(binding.widget(),previous);
                    if(samePage&&!preserve&&prior==null&&(lastHistory.isEmpty()||
                            message.createdAt()>=lastHistory.getLast().createdAt()))
                        GtkMotion.fadeIn(binding.widget(),GtkMotion.SHORT);
                }
                Box widget=binding.widget();
                if(!Objects.equals(widget.getPrevSibling(),previous))messages.reorderChildAfter(widget,previous);
                previous=widget;
                binding.bubble.context(preceding,byId.get(message.replyToMessageId()),id.equals(unreadBoundary));
                preceding=message;
            }
        }
        pendingScroll = samePage ? position : 0.0;
        pendingBottom = bottom;
        long generation = ++scrollGeneration;
        String anchor=anchorId;
        double delta=anchorDelta;
        GLib.timeoutAdd(GLib.PRIORITY_LOW,animateBoundary?GtkMotion.SHORT+48:32, () -> {
            if (closed.get() || generation != scrollGeneration || pendingScroll == null) return false;
            var value = historyScroll.getVadjustment();
            double max = Math.max(value.getLower(), value.getUpper() - value.getPageSize());
            double target=pendingScroll;
            if(!pendingBottom && anchor!=null) {
                var existing=rows.get(anchor);
                var widget=existing==null?null:existing.bubble.bubble;
                if(widget!=null)try(var arena=Arena.ofConfined()) {
                    var bounds=new Rect(arena);
                    if(widget.computeBounds(content,bounds))target=bounds.getY()+delta;
                }
            }
            double next=pendingBottom ? max : Math.max(value.getLower(), Math.min(target,max));
            if(Math.abs(value.getValue()-next)>0.5)value.setValue(next);
            pendingScroll = null;
            return false;
        });
    }

    private void updateMetadata(List<ConversationMessage> history){
        for(int i=0;i<history.size();i++){
            ConversationMessage next=history.get(i);
            if(next.equals(lastHistory.get(i)))continue;
            RowBinding binding=rows.get(next.messageId());
            if(binding!=null)binding.update(next);
        }
    }

    private static boolean sameLayout(List<ConversationMessage> a,List<ConversationMessage> b){
        if(a.size()!=b.size())return false;
        for(int i=0;i<a.size();i++){
            ConversationMessage next=a.get(i),old=b.get(i);
            if(!sameContent(next,old)||!Objects.equals(next.attachment(),old.attachment()))return false;
        }
        return true;
    }

    private static boolean sameContent(ConversationMessage a,ConversationMessage b){
        return sameStructure(a,b)&&Objects.equals(a.text(),b.text())&&a.revision()==b.revision();
    }

    private static boolean sameStructure(ConversationMessage a,ConversationMessage b){
        return a!=null&&b!=null&&Objects.equals(a.messageId(),b.messageId())
                &&Objects.equals(a.peerId(),b.peerId())&&Objects.equals(a.sourceId(),b.sourceId())
                &&a.createdAt()==b.createdAt()&&a.outgoing()==b.outgoing()
                &&Objects.equals(a.replyToMessageId(),b.replyToMessageId())
                &&a.forwarded()==b.forwarded();
    }

    private static boolean canReuse(ConversationMessage old,ConversationMessage next){
        return sameStructure(old,next)&&(old.attachment()==null&&next.attachment()==null
                ||old.attachment()!=null&&next.attachment()!=null
                &&old.attachment().transferId().equals(next.attachment().transferId())
                &&old.attachment().presentation()==next.attachment().presentation());
    }

    private static final class RowBinding {
        final MessageBubble bubble;
        final AttachmentWidgets attachment;

        RowBinding(ConversationMessage message,Actions actions,FileOperations files){
            attachment=message.attachment()==null?null:new AttachmentWidgets(message,actions,files);
            bubble=new MessageBubble(message,attachment,actions);
        }

        Box widget(){return bubble.row;}

        void update(ConversationMessage message){
            if(attachment!=null)attachment.updateMessage(message);
            bubble.update(message);
        }

        void releasePhoto(){
            if(attachment!=null)attachment.releasePhoto();
        }

        void dispose(){
            bubble.menu.dispose();
            bubble.clearSelection();
            releasePhoto();
        }
    }

    void clearSelections(){
        for(RowBinding binding:rows.values())binding.bubble.clearSelection();
    }

    boolean menuOpen(){
        return rows.values().stream().anyMatch(binding->binding.bubble.menu.isOpen());
    }

    boolean dismissMenu(){
        for(RowBinding binding:rows.values())if(binding.bubble.menu.dismiss())return true;
        return false;
    }

    private void clearMessages(){
        for(RowBinding binding:rows.values())binding.dispose();
        rows.clear();
        clear(messages);
    }
}
