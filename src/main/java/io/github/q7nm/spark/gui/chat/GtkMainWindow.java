package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.UiUpdates;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.GtkApplication;
import io.github.q7nm.spark.gui.GuiWorkers;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;
import io.github.q7nm.spark.gui.notifications.DesktopNotifications;

import io.github.q7nm.spark.app.AppEvent;
import io.github.q7nm.spark.app.FileOperations;
import io.github.q7nm.spark.files.image.ImageCompression;
import io.github.q7nm.spark.messaging.model.FileAttachment;
import org.gnome.gtk.FileDialog;
import java.nio.file.Path;
import java.net.URI;
import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.messaging.model.HistoryWindow;
import io.github.q7nm.spark.messaging.model.ConversationSummary;
import io.github.q7nm.spark.peer.DirectoryEntry;
import org.gnome.glib.GLib;
import org.gnome.gdk.ModifierType;
import org.gnome.gtk.EventControllerKey;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.TextView;
import org.gnome.gtk.TextIter;
import java.lang.foreign.Arena;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import java.util.LinkedHashMap;
import java.util.Map;
import org.gnome.adw.ToolbarView;
import io.github.q7nm.spark.gui.widgets.ToastFeedback;
import org.gnome.adw.ApplicationWindow;
import org.gnome.adw.HeaderBar;
import io.github.q7nm.spark.gui.dialogs.ApplicationMenu;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Paned;
import org.gnome.gtk.Align;
import org.gnome.gtk.Spinner;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;
import io.github.q7nm.spark.gui.chat.ChatSidebar.Row;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class GtkMainWindow {
    private static final int PAGE_SIZE = 50;
    private static final int HISTORY_WINDOW=100,HISTORY_STEP=50;

    private enum Mode { CHATS, CONTACTS, ARCHIVE }

    private static final int SIDEBAR=1,HISTORY=2,PROFILE=4,NETWORK=8,OPERATIONS=16;
    private static final int ALL=SIDEBAR|HISTORY|PROFILE|NETWORK|OPERATIONS;

    private record SidebarRequest(Mode mode,String query,int limit,long generation) {}
    private record HistoryRequest(String peerId,long generation,String anchor,String fallback,int newerCount,String target) {}
    private record Request(SidebarRequest sidebar,HistoryRequest history) {}
    private record SidebarSnapshot(List<Row> rows,boolean more,long archiveUnread) {}
    private record ProfileSnapshot(String name,byte[] selfAvatar,String peerLabel,String peerStatus,byte[] peerAvatar) {}
    private record NetworkSnapshot(int connected,int port) {}
    private record Snapshot(SidebarSnapshot sidebar,HistoryWindow history,ProfileSnapshot profile,
                            NetworkSnapshot network,List<FileOperations.Snapshot> operations,int failed) {}

    private final ApplicationWindow window;
    private final ToolbarView toolbar;
    private final HeaderBar header;
    private final GtkApplication.Session session;
    private final NodeRuntime runtime;
    private final ExecutorService commands,queries,media;
    private final GtkPanels panels;
    private final DesktopNotifications notifications;
    private final ConversationActivity activity;
    private final ChatSidebar sidebar = new ChatSidebar();
    private final SidebarAvatars avatars = new SidebarAvatars();
    private final GlobalSearchPage globalSearch,localSearch;
    private final Stack chatHeaders=new Stack(),chatPages=new Stack();
    private final Stack chatSurface=new Stack();
    private final Spinner chatLoading=new Spinner();
    private final ChatHeader chatHeader=new ChatHeader();
    private final ChatRouteIndicator chatRoute;
    private final Button peerDetails=chatHeader.profile;
    private final Button searchChat=chatHeader.search;
    private String highlightedMessage;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean idleScheduled = new AtomicBoolean();
    private final AtomicInteger eventChanges = new AtomicInteger();
    private final ChatHistory historyView;
    private final ToastFeedback toasts = new ToastFeedback();
    private final ChatHistory.Actions attachmentActions = new ChatHistory.Actions() {
        public void restoreFocus(){restoreComposerFocus();}
        public boolean available(ConversationMessage message) { return current(message) && !choosingFile && !confirmationOpen && !panels.isOpen() && !closed.get(); }
        public void reply(ConversationMessage message) { chooseReply(message); }
        public void edit(ConversationMessage message) { chooseEdit(message); }
        public void forward(ConversationMessage message) { panels.forward(message); }
        public void preview(ConversationMessage message) { panels.preview(message,()->chooseExport(message)); }
        public void export(ConversationMessage message) { chooseExport(message); }
        public void fileAction(Supplier<? extends FileOperations.Operation<?>> operation,String text) { GtkMainWindow.this.fileAction(operation,text); }
        public void confirmFile(String prompt,Supplier<? extends FileOperations.Operation<?>> operation,String text) { GtkMainWindow.this.confirmFile(prompt,operation,text); }
        public void delete(ConversationMessage message) { chooseDelete(message); }
        public void jumpToReply(ConversationMessage message) {
            if(available(message)&&message.replyToMessageId()!=null)
                jumpTo(new GtkPanels.Jump(message.peerId(),selectedLabel,0,message.replyToMessageId()));
        }
        public void retry(ConversationMessage message) {
            perform(() -> runtime.getChatService().retryText(message.peerId(),message.messageId()),"Message queued for retry.",() -> {});
        }
    };
    private final AtomicInteger fileChanges = new AtomicInteger();
    private final Label status = new Label("");
    private final Entry search = sidebar.search;
    private final Button chats = sidebar.chats;
    private final Button contacts = sidebar.contacts;
    private final Button archive = sidebar.archive;
    private final ChatComposer chatComposer=new ChatComposer();
    private final TextView composer=chatComposer.field;
    private final Button send=chatComposer.send,sendFile=chatComposer.attach,cancelContext=chatComposer.cancel;
    private boolean choosingFile;
    private long attachmentPreparation;
    private final Label peerProfileStatus=chatHeader.status;
    private final Label typing=chatHeader.typing;
    private final Label actionStatus = new Label("");
    private final Map<String, Draft> drafts = new LinkedHashMap<>();
    private record Draft(String text, String reply, String edit, String original, String description) {}
    private String replyId, editId, originalDraft, description = "";
    private boolean confirmationOpen;
    private boolean actionPending, textSubmissionPending, programmaticChange;
    private long lastInput,composerRevision;
    private boolean latestEditPending;
    private Mode mode = Mode.CHATS;
    private int sidebarLimit=PAGE_SIZE;
    private long sidebarGeneration;
    private boolean sidebarPrefetchFailed;
    private String historyAnchor,historyFallback;
    private int historyNewerCount;
    private boolean historyPrefetchFailed;
    private String selected;
    private String selectedLabel;
    private boolean loading;
    private int dirty,failedAreas;
    private long selectionGeneration;
    private Runnable unsubscribe = () -> {};
    private SidebarSnapshot lastSidebar;
    private SidebarRequest lastSidebarRequest;
    private HistoryWindow lastHistory;
    private HistoryRequest lastHistoryRequest;
    private List<FileOperations.Snapshot> lastOperations=List.of();

    public GtkMainWindow(ApplicationWindow window, ToolbarView toolbar, HeaderBar header, GtkApplication.Session session, GuiWorkers workers) {
        this.window = window;
        this.toolbar = toolbar;
        this.header = header;
        this.session = session;
        this.runtime = session.runtime();
        this.commands=workers.commands();
        this.queries=workers.queries();
        this.media=workers.media();
        this.chatRoute = new ChatRouteIndicator(runtime, workers.observations(), closed, chatHeader.connection, sidebar);
        this.panels = new GtkPanels(window, runtime, commands, workers.dialogs(), this::refresh);
        this.globalSearch = new GlobalSearchPage(window,runtime,workers.search(),closed,this::closeGlobalSearch,
                this::jumpTo,row->select(row),()->!actionPending&&!choosingFile&&!confirmationOpen&&!panels.isOpen());
        this.localSearch=new GlobalSearchPage(window,runtime,workers.search(),closed,this::closeLocalSearch,
                target->{closeLocalSearch();jumpTo(target);},row->{},
                ()->!actionPending&&!choosingFile&&!confirmationOpen&&!panels.isOpen(),true);
        this.notifications = new DesktopNotifications(runtime);
        this.activity = new ConversationActivity(runtime,commands,closed,() -> selected,typing,sidebar::updateTyping);
        workers.afterCommands(activity::stopTypingOnWorker);
        this.historyView = new ChatHistory(closed,attachmentActions,runtime.getFileOperations());
    }

    public void show() {
        window.setDefaultSize(1080, 720);
        Paned root = new Paned(Orientation.HORIZONTAL);

        var menu=ApplicationMenu.install(window,header,panels::settings,
                ()->!closed.get()&&!actionPending&&!choosingFile&&!confirmationOpen&&!panels.isOpen());
        sidebar.build(window,session.profileName(),
                ()->{if(!actionPending&&!choosingFile&&!confirmationOpen)panels.profile();},
                this::openGlobalSearch,window::close,()->switchMode(Mode.CHATS),globalSearch);
        root.setStartChild(sidebar.widget());

        ChatStyle.install(window);
        Box chat = new Box(Orientation.VERTICAL, 6);
        chat.setHexpand(true);
        chatHeaders.setTransitionType(StackTransitionType.CROSSFADE);
        chatHeaders.setVhomogeneous(false);
        chatHeaders.addNamed(chatHeader.widget(),"chat");
        chatHeaders.addNamed(localSearch.header(),"search");
        chatHeaders.setVisibleChildName("chat");
        chatHeaders.setVisible(false);
        chat.append(chatHeaders);
        Box conversation=new Box(Orientation.VERTICAL,6);
        conversation.setVexpand(true);
        conversation.addCssClass("spark-chat-drop");
        installFileDrop(conversation);
        chatPages.setVexpand(true);chatPages.setHexpand(true);
        chatPages.addNamed(conversation,"chat");
        chatPages.addNamed(localSearch.widget(),"search");
        chatPages.setVisibleChildName("chat");
        typing.onNotify("visible",ignored->UiUpdates.visible(peerProfileStatus,
                !typing.getVisible()&&!peerProfileStatus.getText().isBlank()));
        peerDetails.onClicked(() -> { if (selected != null && !actionPending && !choosingFile) panels.contact(selected); });
        searchChat.onClicked(this::openLocalSearch);
        conversation.append(toasts.wrap(historyView.panel()));
        historyView.latestAction(()->{
            if(selected==null||actionPending||choosingFile||confirmationOpen)return;
            latestHistory(selected);
            refresh(HISTORY);
        });
        historyView.widget().getVadjustment().onNotify("value",ignored->{
            if(!loading&&!historyView.scrollPending())historyPrefetchFailed=false;
        });
        status.setWrap(true);
        UiUpdates.visible(status,false);
        conversation.append(status);
        actionStatus.setWrap(true);
        UiUpdates.visible(actionStatus,false);
        actionStatus.addCssClass("error");
        conversation.append(actionStatus);
        conversation.append(chatComposer.widget());
        peerDetails.setFocusOnClick(false);searchChat.setFocusOnClick(false);
        send.onClicked(this::submit);
        sendFile.onClicked(this::chooseFile);
        cancelContext.onClicked(() -> {
            cancelAction();
            focusComposer();
        });
        composer.getBuffer().onChanged(() -> {
            composerRevision++;
            if (!programmaticChange) {
                lastInput = System.nanoTime();
                updateTyping();
            }
            updateComposer();
        });
        EventControllerKey keys = new EventControllerKey();
        keys.setPropagationPhase(PropagationPhase.CAPTURE);
        keys.onKeyPressed((key, code, modifiers) -> {
            if((key==0x76||key==0x56)&&modifiers.contains(ModifierType.CONTROL_MASK)
                    &&!modifiers.contains(ModifierType.SHIFT_MASK)&&!modifiers.contains(ModifierType.ALT_MASK)
                    &&pasteImage())return true;
            if(key==0xff1b&&(replyId!=null||editId!=null)&&!actionPending&&!choosingFile&&!confirmationOpen){
                cancelAction();return true;
            }
            if(key==0xff52&&!modifiers.contains(ModifierType.SHIFT_MASK)
                    &&!modifiers.contains(ModifierType.CONTROL_MASK)&&!modifiers.contains(ModifierType.ALT_MASK)
                    &&!modifiers.contains(ModifierType.SUPER_MASK)&&editLatest())return true;
            if ((key == 0xff0d || key == 0xff8d)
                    && !modifiers.contains(ModifierType.SHIFT_MASK)
                    && !modifiers.contains(ModifierType.CONTROL_MASK)
                    && !modifiers.contains(ModifierType.ALT_MASK)) {
                submit();
                return true;
            }
            return false;
        });
        composer.addController(keys);
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT, 200, () -> {
            if (closed.get()) return false;
            int changes=fileChanges.getAndSet(0);
            if(changes!=0)refresh(changes);
            return true;
        });
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 500, () -> {
            if (closed.get()) return false;
            updateTyping();
            updateConversationActivity();
            chatRoute.tick();
            prefetchSidebar();
            return true;
        });
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,10000,()->{
            if(closed.get())return false;
            prioritizeProfiles();
            return true;
        });
        updateComposer();
        chatSurface.setVexpand(true);
        chatSurface.setHexpand(true);
        chatSurface.setHhomogeneous(false);
        chatSurface.setVhomogeneous(false);
        chatSurface.setTransitionType(StackTransitionType.CROSSFADE);
        chatSurface.addNamed(chatPages,"chat");
        chatLoading.setHalign(Align.CENTER);
        chatLoading.setValign(Align.CENTER);
        chatSurface.addNamed(chatLoading,"loading");
        chatSurface.setVisibleChildName("chat");
        chat.append(chatSurface);
        root.setEndChild(chat);
        root.setResizeStartChild(false);
        root.setResizeEndChild(true);
        root.setShrinkStartChild(false);
        root.setShrinkEndChild(false);
        root.setWideHandle(true);
        root.setPosition(320);
        toolbar.setContent(root);
        EventControllerKey searchKeys=new EventControllerKey();
        searchKeys.setPropagationPhase(PropagationPhase.CAPTURE);
        searchKeys.onKeyPressed((key,code,modifiers)->{
            if(window.getVisibleDialog()!=null
                    || (menu.getPopover()!=null&&menu.getPopover().getVisible()))return false;
            if(key==0xff1b&&historyView.dismissMenu())return true;
            if(key==0xff1b&&(localSearch.isOpen()||"search".equals(chatHeaders.getVisibleChildName())
                    ||"search".equals(chatPages.getVisibleChildName()))&&!panels.isOpen()&&!confirmationOpen&&!choosingFile){
                closeLocalSearch();return true;
            }
            if(key==0xff1b&&globalSearch.isOpen()&&!panels.isOpen()&&!confirmationOpen&&!choosingFile){
                closeGlobalSearch();return true;
            }
            if((key==0x66||key==0x46)&&modifiers.contains(ModifierType.CONTROL_MASK)
                    &&!modifiers.contains(ModifierType.ALT_MASK)
                    &&!actionPending&&!choosingFile&&!confirmationOpen&&!panels.isOpen()){
                if(modifiers.contains(ModifierType.SHIFT_MASK)){if(selected!=null)openLocalSearch();else return false;}
                else openGlobalSearch();
                return true;
            }
            return false;
        });
        window.addController(searchKeys);

        chats.onClicked(() -> switchMode(Mode.CHATS));
        contacts.onClicked(() -> switchMode(Mode.CONTACTS));
        archive.onClicked(() -> switchMode(Mode.ARCHIVE));
        sidebar.addContact.onClicked(this::openAddContact);
        search.onChanged(()->{
            if(mode==Mode.CONTACTS){
                resetSidebarWindow();
                refresh(SIDEBAR);
            }
        });
        sidebar.onScroll(()->{if(!loading)sidebarPrefetchFailed=false;});
        window.onNotify("is-active",ignored->{
            if(!window.isActive()&&!historyView.menuOpen())historyView.clearSelections();
        });
        window.onCloseRequest(() -> {
            globalSearch.close();localSearch.close();
            stopTyping();
            activity.clearFocus();
            closed.set(true);
            historyView.clearPhotos();
            unsubscribe.run();
            notifications.close();
            return false;
        });
        unsubscribe = runtime.subscribe(event -> {
            if (event instanceof AppEvent.NotificationRequested notice) notifications.offer(notice.notice());
            if (event instanceof AppEvent.TypingChanged) {
                activity.requestTypingWork();
            }
            if (event instanceof AppEvent.RoutesChanged || event instanceof AppEvent.NetworkChanged) {
                chatRoute.invalidate();
            }
            if(event instanceof AppEvent.ConversationsChanged)invalidate(SIDEBAR|HISTORY);
            if(event instanceof AppEvent.DirectoryChanged || event instanceof AppEvent.ProfileChanged)
                invalidate(SIDEBAR|PROFILE);
            if(event instanceof AppEvent.NetworkChanged)invalidate(NETWORK);
            if(event instanceof AppEvent.FileTransfersChanged)
                fileChanges.getAndUpdate(value->value|SIDEBAR|HISTORY|OPERATIONS);
            if(event instanceof AppEvent.FileOperationsChanged)
                fileChanges.getAndUpdate(value->value|OPERATIONS);
        });
        switchMode(Mode.CHATS);
    }

    private void openGlobalSearch(){
        if(closed.get()||actionPending||choosingFile||confirmationOpen||panels.isOpen())return;
        if(localSearch.isOpen())closeLocalSearch();
        sidebar.showSearch(true);
        globalSearch.open();
    }

    private void closeGlobalSearch(){
        globalSearch.close();
        sidebar.showSearch(false);
    }

    private void openLocalSearch(){
        if(closed.get()||selected==null||actionPending||choosingFile||confirmationOpen||panels.isOpen())return;
        if(globalSearch.isOpen())closeGlobalSearch();
        stopTyping();historyView.dismissMenu();
        localSearch.open(selected);
        syncLocalSearchView();
        localSearch.focus();
    }

    private void closeLocalSearch(){
        boolean restoreFocus=localSearch.isOpen()
                ||"search".equals(chatHeaders.getVisibleChildName())
                ||"search".equals(chatPages.getVisibleChildName());
        localSearch.close();
        syncLocalSearchView();
        if(restoreFocus)focusComposer();
    }

    private void syncLocalSearchView(){
        if(selected==null&&localSearch.isOpen())localSearch.close();
        boolean searching=selected!=null&&localSearch.isOpen();
        String page=searching?"search":"chat";
        if(!page.equals(chatHeaders.getVisibleChildName()))chatHeaders.setVisibleChildName(page);
        GtkMotion.slide(chatPages,page,searching);
        UiUpdates.visible(chatHeaders,selected!=null);
    }

    private void switchMode(Mode nextMode) {
        if(actionPending||choosingFile||confirmationOpen)return;
        boolean changed=mode!=nextMode;
        mode = nextMode;
        if(changed)resetSidebarWindow();
        sidebar.mode(mode.name(),changed);
        if(changed){
            chatRoute.visiblePeers(List.of());
            sidebar.select(selected);
        }
        refresh(lastSidebar==null?ALL:SIDEBAR);
    }

    private void resetSidebarWindow(){
        sidebarLimit=PAGE_SIZE;
        sidebarGeneration++;
        sidebarPrefetchFailed=false;
    }

    private void prefetchSidebar(){
        if(closed.get()||loading||sidebarPrefetchFailed||lastSidebar==null||!lastSidebar.more()
                ||!request().sidebar().equals(lastSidebarRequest)||globalSearch.isOpen()
                ||!sidebar.nearBottom()||sidebarLimit>Integer.MAX_VALUE-PAGE_SIZE-1)return;
        sidebarLimit+=PAGE_SIZE;
        refresh(SIDEBAR);
    }

    private void openAddContact() {
        if(closed.get()||actionPending||choosingFile||confirmationOpen||panels.isOpen()
                ||window.getVisibleDialog()!=null)return;
        panels.addContact(entry->{
            if(closed.get())return;
            if(globalSearch.isOpen())closeGlobalSearch();
            search.setText("");
            switchMode(Mode.CONTACTS);
            select(new Row(entry.nodeId(),entry.label(),"Contact"));
        },this::restoreComposerFocus);
    }

    private void select(Row row) {
        if (actionPending || choosingFile || confirmationOpen) return;
        closeLocalSearch();
        if (Objects.equals(selected, row.peerId())) {
            focusComposer();
            return;
        }
        if (!Objects.equals(selected, row.peerId())) {
            if (!saveDraft()) return;
            stopTyping();
            chatSurface.setVisibleChildFull("loading",StackTransitionType.NONE);
            chatLoading.setSpinning(true);
            toasts.dismiss();
            Draft draft = drafts.remove(row.peerId());
            replyId = draft == null ? null : draft.reply();
            editId = draft == null ? null : draft.edit();
            originalDraft = draft == null ? null : draft.original();
            description = draft == null ? "" : draft.description();
            setComposer(draft == null ? "" : draft.text());
        }
        highlightedMessage = null;
        selected = row.peerId();
        selectionGeneration++;
        chatRoute.select(selected);
        sidebar.select(selected);
        UiUpdates.text(peerProfileStatus,"");
        UiUpdates.visible(peerProfileStatus,false);
        activity.select(selected,window.isActive() && !panels.isOpen());
        lastInput = 0;
        showActionError("");
        updateComposer();
        selectedLabel = row.label();
        historyAnchor=historyFallback=null;
        historyNewerCount=0;
        historyPrefetchFailed=false;
        chatHeader.select(selectedLabel,row.avatar());
        UiUpdates.visible(typing,false);
        activity.requestTypingWork();
        historyView.reset();
        historyView.renderOperations(selected,List.of(),List.of());
        refresh(HISTORY|PROFILE|OPERATIONS);
    }

    private void showLoadedChat(){
        if(!"loading".equals(chatSurface.getVisibleChildName()))return;
        chatSurface.setVisibleChildFull("chat",StackTransitionType.CROSSFADE);
        chatLoading.setSpinning(false);
        if(!globalSearch.isOpen())restoreComposerFocus();
    }

    private void jumpTo(GtkPanels.Jump target) {
        if (closed.get() || actionPending || choosingFile || confirmationOpen) return;
        select(new Row(target.peer(), target.label(), ""));
        if (!Objects.equals(selected, target.peer())) return;
        highlightedMessage = target.messageId();
        historyAnchor=target.messageId();
        historyFallback=null;
        historyNewerCount=HISTORY_STEP;
        historyView.jumpOnNextRender(target.messageId());
        historyPrefetchFailed=false;
        refresh(HISTORY);
    }

    private void latestHistory(String peer){
        historyAnchor=historyFallback=null;
        historyNewerCount=0;
        highlightedMessage=null;
        historyPrefetchFailed=false;
        historyView.followNextRender(peer);
    }

    private void invalidate(int areas) {
        if(closed.get())return;
        eventChanges.getAndUpdate(value->value|areas);
        if(!idleScheduled.compareAndSet(false,true))return;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
            idleScheduled.set(false);
            int changes=eventChanges.getAndSet(0);
            if(!closed.get()&&changes!=0)refresh(changes);
            return false;
        });
    }

    private Request request(){
        return new Request(new SidebarRequest(mode,mode==Mode.CONTACTS?search.getText():"",sidebarLimit,sidebarGeneration),
                new HistoryRequest(selected,selectionGeneration,historyAnchor,historyFallback,historyNewerCount,highlightedMessage));
    }

    private void refresh(){refresh(ALL);}

    private void refresh(int areas){
        if(closed.get())return;
        dirty|=areas;
        if(loading||dirty==0)return;
        loading=true;
        int batch=dirty;
        dirty=0;
        if((batch&HISTORY)!=0)pinReadingWindow();
        Request requested=request();
        try{
            queries.execute(()->{
                if(closed.get())return;
                Snapshot result=load(requested,batch);
                if(closed.get())return;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                    if(!closed.get())completeRefresh(requested,result,batch);
                    return false;
                });
            });
        }catch(RejectedExecutionException failure){
            completeRefresh(requested,new Snapshot(null,null,null,null,null,batch),batch);
        }
    }

    private void pinReadingWindow(){
        HistoryRequest current=request().history();
        if(historyAnchor!=null||!currentHistory(current)||lastHistory.newer()
                ||!current.equals(lastHistoryRequest)||lastHistory.messages().size()<HISTORY_WINDOW
                ||!historyView.ready(selected)||historyView.scrollPending()
                ||historyView.followingLatest(selected)||historyView.nearBottom())return;
        List<ConversationMessage> items=lastHistory.messages();
        historyAnchor=items.getLast().messageId();
        historyFallback=items.get(items.size()-2).messageId();
        historyNewerCount=0;
    }

    private boolean currentHistory(HistoryRequest requested){
        return lastHistory!=null&&lastHistoryRequest!=null
                &&lastHistoryRequest.generation()==requested.generation()
                &&Objects.equals(lastHistoryRequest.peerId(),requested.peerId());
    }

    private void completeRefresh(Request requested,Snapshot result,int batch){
        loading=false;
        Request current=request();
        int accepted=batch;
        if(!requested.sidebar().equals(current.sidebar()))accepted&=~SIDEBAR;
        if(!requested.history().equals(current.history()))accepted&=~HISTORY;
        if(requested.history().generation()!=current.history().generation())accepted&=~PROFILE;
        dirty|=batch&~accepted;
        int failed=result.failed()&accepted;
        int ready=accepted&~failed;
        failedAreas=(failedAreas&~accepted)|failed;
        if((failed&SIDEBAR)!=0){
            sidebarPrefetchFailed=true;
            if(lastSidebarRequest!=null&&requested.sidebar().generation()==lastSidebarRequest.generation())
                sidebarLimit=lastSidebarRequest.limit();
        }
        if((failed&HISTORY)!=0){
            historyPrefetchFailed=true;
            if(currentHistory(current.history())){
                historyAnchor=lastHistoryRequest.anchor();
                historyFallback=lastHistoryRequest.fallback();
                historyNewerCount=lastHistoryRequest.newerCount();
                highlightedMessage=lastHistoryRequest.target();
            }
            showLoadedChat();
        }
        UiUpdates.text(status,failedAreas==0?"":"Could not load local data.");
        UiUpdates.visible(status,failedAreas!=0);
        if(ready!=0)render(requested,result,ready);
        refresh(0);
    }

    private Snapshot load(Request request,int areas){
        SidebarSnapshot sidebarResult=null;
        HistoryWindow historyResult=null;
        ProfileSnapshot profileResult=null;
        NetworkSnapshot networkResult=null;
        List<FileOperations.Snapshot> operationsResult=null;
        int failed=0;
        if((areas&SIDEBAR)!=0){
            try{sidebarResult=loadSidebar(request.sidebar());}
            catch(Exception failure){failed|=SIDEBAR;}
        }
        if((areas&HISTORY)!=0){
            try{historyResult=loadHistory(request.history());}
            catch(Exception failure){failed|=HISTORY;}
        }
        if((areas&PROFILE)!=0){
            try{profileResult=loadProfile(request.history().peerId());}
            catch(Exception failure){failed|=PROFILE;}
        }
        if((areas&NETWORK)!=0){
            try{networkResult=new NetworkSnapshot(runtime.getConnectedPeerCount(),runtime.getPort());}
            catch(RuntimeException failure){failed|=NETWORK;}
        }
        if((areas&OPERATIONS)!=0){
            try{operationsResult=List.copyOf(runtime.getFileOperations().operations());}
            catch(RuntimeException failure){failed|=OPERATIONS;}
        }
        return new Snapshot(sidebarResult,historyResult,profileResult,networkResult,operationsResult,failed);
    }

    private SidebarSnapshot loadSidebar(SidebarRequest request) throws Exception {
        List<Row> entries;
        if(request.mode()==Mode.CONTACTS){
            List<DirectoryEntry> found=runtime.getContactService().contactsPrefix(request.query(),request.limit()+1);
            entries=found.stream().map(entry->new Row(entry.nodeId(),entry.label(),
                    "Checking…",0,false,0,false,avatars.peer(runtime,entry.nodeId(),entry.label()))).toList();
        }else{
            List<ConversationSummary> found=runtime.getChatService().getConversationsPrefix(
                    request.limit()+1,request.mode()==Mode.ARCHIVE);
            entries=found.stream().map(entry->new Row(entry.peerId(),entry.label(),
                    entry.lastMessage()==null?"No messages yet":(entry.lastMessage().outgoing()?"You: ":"")+preview(entry.lastMessage()),
                    entry.unreadCount(),entry.pinned(),entry.lastMessage()==null?0:entry.lastMessage().createdAt(),
                    false,avatars.peer(runtime,entry.peerId(),entry.label()))).toList();
        }
        return new SidebarSnapshot(List.copyOf(entries.subList(0,Math.min(request.limit(),entries.size()))),
                entries.size()>request.limit(),runtime.getChatService().archivedUnreadCount());
    }

    private HistoryWindow loadHistory(HistoryRequest request) throws Exception {
        if(request.peerId()==null)return new HistoryWindow(List.of(),Map.of(),false,false,true);
        return runtime.getChatService().getHistoryWindow(request.peerId(),HISTORY_WINDOW,
                request.anchor(),request.fallback(),request.newerCount());
    }

    private ProfileSnapshot loadProfile(String peer) throws Exception {
        String name=runtime.getProfileName();
        String peerLabel=peer==null?null:runtime.getPeerLabel(peer);
        return new ProfileSnapshot(name,avatars.self(runtime,session.nodeId(),name),peerLabel,
                peer==null?null:peerStatus(peer),peer==null?null:avatars.peer(runtime,peer,peerLabel));
    }

    private String peerStatus(String peer) throws Exception {
        var entry=runtime.getContactService().getEntry(peer);
        if(!entry.discovered())return "Node not yet discovered";
        return runtime.getCachedPeerProfile(peer).map(profile->Objects.requireNonNull(profile).status()).orElse(null);
    }

    private void render(Request request,Snapshot snapshot,int areas){
        if((areas&NETWORK)!=0)sidebar.connection(snapshot.network().connected(),snapshot.network().port());
        if((areas&PROFILE)!=0){
            ProfileSnapshot profile=snapshot.profile();
            sidebar.profile(profile.name(),profile.selfAvatar());
            if(selected!=null&&profile.peerLabel()!=null){
                selectedLabel=profile.peerLabel();
                chatHeader.update(selectedLabel,profile.peerAvatar(),profile.peerStatus());
            }
        }
        if((areas&SIDEBAR)!=0)renderSidebar(request.sidebar(),snapshot.sidebar());
        boolean operationsChanged=(areas&OPERATIONS)!=0&&!lastOperations.equals(snapshot.operations());
        if((areas&OPERATIONS)!=0)lastOperations=snapshot.operations();
        if((areas&HISTORY)!=0){
            HistoryWindow history=snapshot.history();
            if(!currentHistory(request.history())||!lastHistory.messages().equals(history.messages())||operationsChanged)
                historyView.renderOperations(selected,history.messages(),lastOperations);
            boolean preserve=currentHistory(request.history())&&(lastHistory.newer()||history.newer());
            historyView.render(selected,history.messages(),history.references(),highlightedMessage,preserve);
            if(highlightedMessage!=null&&history.messages().stream().noneMatch(item->highlightedMessage.equals(item.messageId()))){
                highlightedMessage=null;
                if(!history.anchorFound())showActionError("Original message unavailable.");
            }
            List<ConversationMessage> items=history.messages();
            historyAnchor=history.newer()&&!items.isEmpty()?items.getLast().messageId():null;
            historyFallback=historyAnchor!=null&&items.size()>1?items.get(items.size()-2).messageId():null;
            historyNewerCount=0;
            historyPrefetchFailed=false;
            lastHistory=history;
            lastHistoryRequest=request().history();
        }else if(operationsChanged){
            List<ConversationMessage> messages=currentHistory(request().history())?lastHistory.messages():List.of();
            historyView.renderOperations(selected,messages,lastOperations);
        }
        if((areas&(SIDEBAR|PROFILE))!=0)prioritizeProfiles();
        if((areas&(SIDEBAR|HISTORY))!=0)updateComposer();
        if((areas&HISTORY)!=0)showLoadedChat();
    }

    private void renderSidebar(SidebarRequest request,SidebarSnapshot snapshot){
        sidebar.archiveUnread(snapshot.archiveUnread());
        boolean reset=lastSidebarRequest==null||lastSidebarRequest.generation()!=request.generation();
        sidebarPrefetchFailed=false;
        if(lastSidebar==null||!request.equals(lastSidebarRequest)||!lastSidebar.rows().equals(snapshot.rows()))
            sidebar.render(snapshot.rows(),request.mode().name(),selected,reset,row->{
                if(actionPending||choosingFile||confirmationOpen||mode!=request.mode()||sidebarGeneration!=request.generation())return;
                select(row);
            });
        chatRoute.visiblePeers(snapshot.rows().stream().map(Row::peerId).toList());
        lastSidebar=snapshot;
        lastSidebarRequest=request;
    }

    private void prioritizeProfiles(){
        var peers=new ArrayList<String>();
        if(selected!=null)peers.add(selected);
        if(lastSidebar!=null)for(Row row:lastSidebar.rows())peers.add(row.peerId());
        runtime.prioritizePeerProfiles(peers);
    }

    private void fileAction(Supplier<? extends FileOperations.Operation<?>> operation, String message) {
        perform(() -> Objects.requireNonNull(operation.get()).completion(), message, () -> {}, true);
    }

    private void confirmFile(String prompt, Supplier<? extends FileOperations.Operation<?>> operation, String message) {
        confirmAction(prompt,"Confirm",()->fileAction(operation,message));
    }

    private void confirmAction(String prompt,String accept,Runnable action) {
        if(closed.get()||selected==null||actionPending||choosingFile||confirmationOpen)return;
        String peer=selected;
        confirmationOpen=true;
        updateComposer();
        try {
            io.github.q7nm.spark.gui.widgets.GtkWidgets.confirm(window,prompt,accept,()->{
                confirmationOpen=false;
                updateComposer();
                if(!closed.get()&&Objects.equals(selected,peer)&&!actionPending) {
                    cancelAction();
                    action.run();
                }
            },()->{
                confirmationOpen=false;
                updateComposer();
                restoreComposerFocus();
            });
        } catch(RuntimeException error) {
            confirmationOpen=false;
            updateComposer();
            showActionError("Could not display confirmation.");
        }
    }

    private static Path localPath(org.gnome.gio.File file) {
        if (file == null) throw new IllegalArgumentException("No file selected");
        URI uri = URI.create(file.getUri());
        if (!"file".equalsIgnoreCase(uri.getScheme())) throw new IllegalArgumentException("Choose a local file");
        return Path.of(uri);
    }

    private boolean canAttach(){
        return !closed.get()&&selected!=null&&!actionPending&&!choosingFile&&editId==null
                &&!confirmationOpen&&!panels.isOpen()&&!localSearch.isOpen();
    }

    private void installFileDrop(Box conversation){
        var type=org.gnome.gdk.FileList.getType();
        if(type==null)return;
        var target=new org.gnome.gtk.DropTarget(type,org.gnome.gdk.DragAction.COPY);
        target.setPropagationPhase(PropagationPhase.CAPTURE);
        target.onAccept(drop->drop!=null&&canAttach()&&drop.getFormats().containGtype(type));
        target.onDrop((value,x,y)->{
            if(value==null||!canAttach())return false;
            try{
                var boxed=value.getBoxed();
                if(boxed==null||boxed.equals(java.lang.foreign.MemorySegment.NULL))return false;
                var list=new org.gnome.gdk.FileList(boxed).getFiles();
                var iterator=list.iterator();
                if(!iterator.hasNext())return false;
                Path source=localPath(iterator.next());
                if(iterator.hasNext()){showActionError("Drop one file at a time.");return false;}
                String peer=selected,reply=replyId,caption=composeText();
                choosingFile=true;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                    if(closed.get())return false;
                    updateComposer();
                    prepareAttachment(source,peer,reply,caption);
                    return false;
                });
                return true;
            }catch(RuntimeException invalid){finishFileChoice("Choose a local file.");return false;}
        });
        conversation.addController(target);
    }

    private void chooseFile() {
        if(!canAttach())return;
        String peer=selected,reply=replyId,caption=composeText();
        FileDialog dialog=new FileDialog();
        dialog.setTitle("Choose a file or image");dialog.setModal(true);
        choosingFile=true;updateComposer();
        try{
            dialog.open(window,null,result->{
                Path chosen;
                try{chosen=localPath(dialog.openFinish(result));}
                catch(org.javagi.base.GErrorException dismissed){finishFileChoice("");return;}
                catch(IllegalArgumentException invalid){finishFileChoice("Choose a local file.");return;}
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                    prepareAttachment(chosen,peer,reply,caption);
                    return false;
                });
            });
        }catch(RuntimeException error){finishFileChoice("Could not open file chooser.");}
    }

    private void prepareAttachment(Path source,String peer,String reply,String caption){
        if(closed.get()||!Objects.equals(selected,peer)){finishFileChoice("");return;}
        long request=++attachmentPreparation;
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,15000,()->{
            if(!closed.get()&&choosingFile&&attachmentPreparation==request)
                finishFileChoice("Attachment preparation timed out.");
            return false;
        });
        try{
            media.execute(()->{
                if(closed.get())return;
                AttachmentDialog.Preview prepared=null;
                try{prepared=AttachmentDialog.prepare(source);}catch(Exception|LinkageError ignored){}
                AttachmentDialog.Preview preview=prepared;
                if(closed.get()){if(preview!=null)wipe(preview.image());return;}
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                    if(closed.get()||request!=attachmentPreparation||!choosingFile){
                        if(preview!=null)wipe(preview.image());return false;
                    }
                    if(!Objects.equals(selected,peer)){
                        if(preview!=null)wipe(preview.image());finishFileChoice("");return false;
                    }
                    attachmentPreparation++;
                    if(preview==null){finishFileChoice("Could not open the selected file.");return false;}
                    showAttachment(peer,caption,preview,selection->{
                        var files=runtime.getFileOperations();
                        return (selection.compressed()?files.offerImage(peer,source,ImageCompression.Mode.COMPRESSED,selection.caption(),reply)
                                :files.offer(peer,source,selection.caption(),reply)).completion();
                    },()->{});
                    return false;
                });
            });
        }catch(RuntimeException error){finishFileChoice("Could not prepare the attachment.");}
    }

    private boolean pasteImage(){
        if(!canAttach())return false;
        var clipboard=composer.getClipboard();
        var formats=clipboard.getFormats();
        var type=org.gnome.gdk.Texture.getType();
        if(type==null||formats==null||!formats.containGtype(type))return false;
        String peer=selected,reply=replyId,caption=composeText();
        choosingFile=true;updateComposer();
        try{
            clipboard.readTextureAsync(null,result->{
                if(closed.get()||!Objects.equals(selected,peer)){finishFileChoice("");return;}
                try{
                    var texture=clipboard.readTextureFinish(result);
                    if(texture==null||texture.getWidth()<=0||texture.getHeight()<=0
                            ||texture.getWidth()>ImageCompression.MAX_DIMENSION||texture.getHeight()>ImageCompression.MAX_DIMENSION
                            ||(long)texture.getWidth()*texture.getHeight()>ImageCompression.MAX_PIXELS){
                        finishFileChoice("Clipboard image exceeds supported dimensions.");return;
                    }
                    media.execute(()->{if(!closed.get())prepareClipboard(texture,peer,reply,caption);});
                }catch(Exception error){finishFileChoice("Could not read the clipboard image.");}
            });
        }catch(RuntimeException error){finishFileChoice("Could not read the clipboard image.");}
        return true;
    }

    private void prepareClipboard(org.gnome.gdk.Texture texture,String peer,String reply,String caption){
        byte[] bytes=null,thumbnail=null;
        try{
            bytes=texture.saveToPngBytes();
            if(bytes==null||bytes.length==0||bytes.length>ImageCompression.MAX_INPUT_BYTES)
                throw new IllegalArgumentException("Clipboard image too large");
            thumbnail=ImageCompression.preview(bytes,340);
            byte[] png=bytes;
            var preview=new AttachmentDialog.Preview("clipboard.png",png.length,thumbnail);
            if(closed.get()){wipe(png);wipe(thumbnail);return;}
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                if(closed.get()||!Objects.equals(selected,peer)){
                    wipe(png);wipe(preview.image());finishFileChoice("");return false;
                }
                showAttachment(peer,caption,preview,selection->runtime.getFileOperations()
                        .offerClipboardImage(peer,png,selection.compressed()?ImageCompression.Mode.COMPRESSED:
                                ImageCompression.Mode.ORIGINAL,selection.caption(),reply).completion(),()->wipe(png));
                return false;
            });
        }catch(Exception error){
            wipe(bytes);wipe(thumbnail);
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{finishFileChoice("Could not prepare the clipboard image.");return false;});
        }
    }

    private void showAttachment(String peer,String caption,AttachmentDialog.Preview preview,
            java.util.function.Function<AttachmentDialog.Selection,CompletionStage<?>> enqueue,Runnable cleanup){
        try{
            AttachmentDialog.show(window,preview,caption,selection->{
                choosingFile=false;
                if(closed.get()||!Objects.equals(selected,peer)||actionPending){cleanup.run();updateComposer();return;}
                stopTyping();actionPending=true;updateComposer();showActionError("");
                try{
                    enqueue.apply(selection).whenComplete((value,error)->finishAction(error==null,
                            "File offer queued.",()->{
                                setComposer("");replyId=editId=originalDraft=null;description="";
                                latestHistory(peer);
                            },true));
                }catch(RuntimeException error){finishAction(false,"File offer queued.",()->{},true);}
                finally{cleanup.run();}
            },()->{cleanup.run();finishFileChoice("");});
        }catch(RuntimeException|LinkageError error){
            wipe(preview.image());cleanup.run();finishFileChoice("Could not display the attachment.");
            System.err.println("[spark] Attachment dialog failed: "+error.getClass().getSimpleName());
        }
    }

    private static void wipe(byte[] bytes){if(bytes!=null)java.util.Arrays.fill(bytes,(byte)0);}

    private void finishFileChoice(String error){
        attachmentPreparation++;
        choosingFile=false;
        if(closed.get())return;
        updateComposer();
        if(!error.isEmpty())showActionError(error);
        restoreComposerFocus();
    }

    private void chooseExport(ConversationMessage message) {
        if (!current(message) || choosingFile || !message.attachment().canExport()) return;
        FileAttachment file = message.attachment();
        FileDialog dialog = new FileDialog();
        dialog.setTitle("Save verified file");
        dialog.setModal(true);
        String name = file.fileName();
        if (name != null && !name.isBlank() && !name.equals(".") && !name.equals("..")
                && name.chars().noneMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c))) {
            dialog.setInitialName(name);
        }
        choosingFile = true;
        updateComposer();
        dialog.save(window, null, result -> {
            Path destination = null;
            try {
                destination = localPath(dialog.saveFinish(result));
            } catch (org.javagi.base.GErrorException dismissed) {
            } catch (IllegalArgumentException invalid) {
                if (!closed.get()) showActionError("Choose a local destination.");
            } finally {
                choosingFile = false;
            }
            if (closed.get()) return;
            updateComposer();
            if (destination == null || !current(message)) {
                restoreComposerFocus();
                return;
            }
            Path chosen = destination;
            fileAction(() -> runtime.getFileOperations().export(file.transferId(), chosen), "Verified file saved.");
        });
    }

    private String composeText() {
        try (Arena arena = Arena.ofConfined()) {
            TextIter start = new TextIter(arena);
            TextIter end = new TextIter(arena);
            var buffer = composer.getBuffer();
            buffer.getStartIter(start);
            buffer.getEndIter(end);
            return buffer.getText(start, end, true);
        }
    }

    private void setComposer(String text) {
        programmaticChange = true;
        try {
            composer.getBuffer().setText(text, -1);
        } finally {
            programmaticChange = false;
        }
    }

    private boolean saveDraft() {
        if (selected == null) return true;
        String text = composeText();
        if (text.isEmpty() && replyId == null && editId == null) {
            drafts.remove(selected);
            return true;
        }
        if (!drafts.containsKey(selected) && drafts.size() >= 64) {
            showActionError("Too many open drafts. Send or clear this draft before switching.");
            return false;
        }
        drafts.put(selected, new Draft(text, replyId, editId, originalDraft, description));
        return true;
    }

    private void updateComposer() {
        syncLocalSearchView();
        boolean available = (!actionPending||textSubmissionPending)&&!choosingFile&&!confirmationOpen;
        boolean enabled = selected != null && available;
        UiUpdates.sensitive(peerDetails,enabled);
        UiUpdates.sensitive(searchChat,enabled);
        sidebar.setActionsEnabled(available,mode.name());
        chatComposer.update(selected!=null,enabled,actionPending,editId!=null,replyId!=null,description,composeText());

    }

    private void focusComposer() {
        if (!closed.get() && selected != null && !actionPending && !choosingFile && !confirmationOpen && !panels.isOpen()
                && !localSearch.isOpen() && window.getVisibleDialog()==null
                && "chat".equals(chatSurface.getVisibleChildName())) {
            composer.grabFocus();
        }
    }

    private void restoreComposerFocus() {
        var focus = window.getFocus();
        if (globalSearch.isOpen() || localSearch.isOpen() || focus != null && (focus.equals(search) || focus.isAncestor(search))) return;
        focusComposer();
    }

    private boolean current(ConversationMessage message) {
        return !actionPending && Objects.equals(selected, message.peerId());
    }

    private void chooseReply(ConversationMessage message) {
        if (!current(message)) return;
        cancelAction();
        replyId = message.messageId();
        description = "Reply: " + preview(message);
        updateComposer();
        composer.grabFocus();
    }

    private boolean canEditLatest(){
        return !closed.get()&&selected!=null&&!actionPending&&!choosingFile&&!confirmationOpen
                &&replyId==null&&editId==null&&!panels.isOpen()&&!globalSearch.isOpen()&&!localSearch.isOpen()
                &&window.getVisibleDialog()==null&&"chat".equals(chatSurface.getVisibleChildName())
                &&composer.hasFocus()&&composeText().isEmpty();
    }

    private boolean editLatest(){
        if(!canEditLatest())return false;
        if(latestEditPending)return true;
        latestEditPending=true;
        String peer=selected;
        long generation=selectionGeneration,revision=composerRevision;
        try{
            queries.execute(()->{
                ConversationMessage message=null;
                boolean failed=false;
                try{message=runtime.getChatService().latestEditableMessage(peer).orElse(null);}
                catch(Exception failure){failed=true;}
                ConversationMessage result=message;
                boolean error=failed;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                    latestEditPending=false;
                    if(generation!=selectionGeneration||revision!=composerRevision||!canEditLatest())return false;
                    if(error)showActionError("Could not load the last sent message.");
                    else if(result!=null)chooseEdit(result);
                    return false;
                });
            });
        }catch(RejectedExecutionException failure){
            latestEditPending=false;
        }
        return true;
    }

    private void chooseEdit(ConversationMessage message) {
        if (!current(message) || !message.outgoing()) return;
        cancelAction();
        originalDraft = composeText();
        editId = message.messageId();
        description = "Editing: " + preview(message);
        setComposer(message.text() == null ? "" : message.text());
        try(var arena=Arena.ofConfined()){
            var end=new TextIter(arena);
            composer.getBuffer().getEndIter(end);
            composer.getBuffer().placeCursor(end);
        }
        updateComposer();
        composer.grabFocus();
    }

    private void cancelAction() {
        if (actionPending) return;
        composerRevision++;
        if (editId != null) setComposer(originalDraft == null ? "" : originalDraft);
        replyId = editId = originalDraft = null;
        description = "";
        updateComposer();
    }

    private void chooseDelete(ConversationMessage message) {
        if(closed.get()||!current(message)||choosingFile||confirmationOpen||panels.isOpen())return;
        confirmationOpen=true;
        updateComposer();
        Runnable dismissed=()->{
            confirmationOpen=false;updateComposer();restoreComposerFocus();
        };
        try{
            DeleteDialog.show(window,message.outgoing(),message.attachment()!=null&&message.attachment().canCancel(),everyone->{
                confirmationOpen=false;updateComposer();
                if(!closed.get()&&current(message))
                    perform(()->runtime.getChatService().deleteMessage(message.peerId(),message.messageId(),everyone),
                            "Deletion requested.",()->{
                                if(message.messageId().equals(replyId)||message.messageId().equals(editId))cancelAction();
                            },true);
            },dismissed);
        }catch(RuntimeException error){
            dismissed.run();showActionError("Could not display confirmation.");
        }
    }

    private void showActionError(String message) {
        UiUpdates.text(actionStatus,message);
        UiUpdates.visible(actionStatus,!message.isBlank());
    }

    private void submit() {
        if (selected == null || actionPending || choosingFile || confirmationOpen) return;
        String text = composeText();
        if (text.isBlank()) return;
        if (text.length() > 262144) {
            showActionError("Message is too long.");
            focusComposer();
            return;
        }
        String peer = selected, reply = replyId, edit = editId;
        stopTyping();
        perform(() -> edit == null ? runtime.getChatService().sendMessage(peer, text, reply, true)
                        : runtime.getChatService().editMessage(peer, edit, text),
                edit == null ? null : "Edit queued.", () -> {
                    setComposer(edit == null ? "" : originalDraft == null ? "" : originalDraft);
                    replyId = editId = originalDraft = null;
                    description = "";
                    if(edit==null) {
                        latestHistory(peer);
                    }
                    lastInput = 0;
                }, true, true);
    }

    private void perform(Supplier<? extends CompletionStage<?>> action, String success, Runnable after) {
        perform(action, success, after, false);
    }

    private void perform(Supplier<? extends CompletionStage<?>> action, String success, Runnable after, boolean restoreFocus) {
        perform(action,success,after,restoreFocus,false);
    }

    private void perform(Supplier<? extends CompletionStage<?>> action, String success, Runnable after,
                         boolean restoreFocus, boolean textSubmission) {
        if (actionPending || choosingFile || closed.get()) return;
        actionPending = true;
        textSubmissionPending = textSubmission;
        updateComposer();
        showActionError("");
        try {
            commands.execute(() -> {
                try {
                    Objects.requireNonNull(action.get()).whenComplete((value, error) -> finishAction(
                            error == null && !Boolean.FALSE.equals(value), success, after, restoreFocus));
                } catch (Exception exception) {
                    finishAction(false, success, after, restoreFocus);
                }
            });
        } catch (RejectedExecutionException failure) {
            finishAction(false,success,after,restoreFocus);
        }
    }

    private void finishAction(boolean success, String message, Runnable after, boolean restoreFocus) {
        if (closed.get()) return;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            if (closed.get()) return false;
            actionPending = false;
            textSubmissionPending = false;
            if (success) {
                after.run();
                toasts.show(message);
            }
            showActionError(success ? "" : "Operation failed. Check message state and settings; retry if appropriate.");
            updateComposer();
            refresh(SIDEBAR|HISTORY|OPERATIONS);
            if (restoreFocus) restoreComposerFocus();
            return false;
        });
    }

    private void updateConversationActivity() {
        boolean active = !closed.get() && window.isActive() && !panels.isOpen()
                && !choosingFile && !confirmationOpen && selected != null && !localSearch.isOpen()
                && window.getVisibleDialog()==null && "chat".equals(chatSurface.getVisibleChildName());
        boolean currentHistory = active && currentHistory(request().history())
                && historyView.ready(selected)&&!historyView.scrollPending();
        activity.tick(selected,active,currentHistory,historyView.widget(),historyView.content(),
                currentHistory?lastHistory.messages():List.of(),historyView.messages());
        historyView.updateLatest(selected!=null,currentHistory(request().history())&&lastHistory.newer());
        if(selected!=null&&historyView.ready(selected)&&!localSearch.isOpen())historyView.updatePhotos();
        if(currentHistory&&!loading&&!historyPrefetchFailed&&!actionPending&&!confirmationOpen
                &&lastHistoryRequest.equals(request().history())&&!historyView.menuOpen()
                &&!lastHistory.messages().isEmpty()){
            List<ConversationMessage> items=lastHistory.messages();
            if(lastHistory.older()&&historyView.nearTop()){
                historyAnchor=items.getFirst().messageId();
                historyFallback=items.size()>1?items.get(1).messageId():null;
                historyNewerCount=HISTORY_STEP;
            }else if(lastHistory.newer()&&historyView.nearBottom()){
                historyAnchor=items.getLast().messageId();
                historyFallback=items.size()>1?items.get(items.size()-2).messageId():null;
                historyNewerCount=HISTORY_STEP;
            }else return;
            highlightedMessage=null;
            refresh(HISTORY);
        }
    }

    private void updateTyping() {
        String peer = selected;
        boolean active = peer != null && window.isActive() && !actionPending
                && !choosingFile && !confirmationOpen && !panels.isOpen() && !localSearch.isOpen()
                && window.getVisibleDialog()==null && editId == null && lastInput != 0
                && System.nanoTime() - lastInput < 3_000_000_000L && !composeText().isBlank();
        activity.updateTyping(active ? peer : null);
    }

    private void stopTyping() {
        lastInput = 0;
        activity.updateTyping(null);
    }

    private static String preview(ConversationMessage message) {
        if (message == null) return "";
        String text = message.attachment() != null ? "File: " + message.attachment().fileName() : message.text();
        return MessageText.singleLine(text, 40);
    }

}
