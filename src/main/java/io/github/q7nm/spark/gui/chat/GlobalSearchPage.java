package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;
import io.github.q7nm.spark.gui.widgets.*;
import io.github.q7nm.spark.messaging.model.HistorySearchPage;
import org.gnome.glib.GLib;
import org.gnome.gtk.*;
import org.gnome.pango.EllipsizeMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class GlobalSearchPage {
    private static final int BATCH=30;
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("dd MMM HH:mm").withZone(ZoneId.systemDefault());
    private enum Scope{MESSAGES,CONTACTS}
    private record Request(long generation,String query,Scope scope,HistorySearchPage.Cursor cursor,int offset,String peer){}
    private record Result(String peer,String label,String detail,String date,String messageId,byte[] avatar){}
    private record Batch(List<Result> results,HistorySearchPage.Cursor next,boolean more,int offset){}
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final AtomicBoolean closed;
    private final Consumer<GtkPanels.Jump> jump;
    private final Consumer<ChatSidebar.Row> select;
    private final BooleanSupplier canSelect;
    private final boolean conversationOnly;
    private String peer;
    private final PeerAvatarCache avatars=new PeerAvatarCache(80);
    private final Box header=new Box(Orientation.HORIZONTAL,6),root=new Box(Orientation.VERTICAL,8);
    private final Stack pages=new Stack();
    private final java.util.EnumMap<Scope,ResultPane> panes=new java.util.EnumMap<>(Scope.class);
    private static final class ResultPane {
        final Box root=new Box(Orientation.VERTICAL,8),rows=new Box(Orientation.VERTICAL,4);
        final Label status=new Label("Search messages or contacts");
        final ScrolledWindow scroll=new ScrolledWindow();
    }
    private final Entry query=FormFields.input("","Search",256);
    private final Button messages=Button.withLabel("Messages"),contacts=Button.withLabel("Contacts");
    private final HashSet<String> seen=new HashSet<>();
    private boolean open,loading,more,ready,jumping,prefetchQueued;
    private long generation;
    private int offset;
    private HistorySearchPage.Cursor cursor;
    private Scope scope=Scope.MESSAGES;

    GlobalSearchPage(Window window,NodeRuntime runtime,ExecutorService worker,AtomicBoolean closed,Runnable back,
                     Consumer<GtkPanels.Jump> jump,Consumer<ChatSidebar.Row> select,BooleanSupplier canSelect){
        this(window,runtime,worker,closed,back,jump,select,canSelect,false);
    }

    GlobalSearchPage(Window window,NodeRuntime runtime,ExecutorService worker,AtomicBoolean closed,Runnable back,
                     Consumer<GtkPanels.Jump> jump,Consumer<ChatSidebar.Row> select,BooleanSupplier canSelect,
                     boolean conversationOnly){
        this.conversationOnly=conversationOnly;
        this.runtime=runtime;this.worker=worker;this.closed=closed;
        this.jump=jump;this.select=select;this.canSelect=canSelect;
        FormFields.install(window);
        Button returnButton=new Button();
        returnButton.setChild(SparkIcons.create(SparkIcons.Kind.LEFT));
        returnButton.addCssClass("spark-sidebar-action");returnButton.setTooltipText("Close search");
        returnButton.onClicked(back::run);
        header.append(returnButton);header.append(query);
        if(conversationOnly){
            header.addCssClass("spark-chat-search-header");
            root.addCssClass("spark-chat-search");
            query.setPlaceholderText("Search in this chat");
        }
        Box tabs=new Box(Orientation.HORIZONTAL,4);tabs.setHomogeneous(true);
        messages.addCssClass("spark-sidebar-mode");contacts.addCssClass("spark-sidebar-mode");
        tabs.append(messages);tabs.append(contacts);
        if(!conversationOnly)root.append(tabs);
        root.setMarginStart(8);root.setMarginEnd(8);root.setMarginBottom(8);root.setVexpand(true);
        pages.setVexpand(true);pages.setHexpand(true);
        pages.setTransitionDuration(GtkMotion.PAGE);
        for(Scope value:Scope.values()){
            if(conversationOnly&&value==Scope.CONTACTS)continue;
            ResultPane pane=new ResultPane();
            if(conversationOnly)pane.status.setText("Search messages and filenames in this chat");
            panes.put(value,pane);
            pane.scroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
            pane.scroll.setOverlayScrolling(false);pane.scroll.setPropagateNaturalWidth(false);
            pane.scroll.setVexpand(true);pane.scroll.setChild(pane.rows);pane.root.append(pane.scroll);
            pane.scroll.addCssClass("spark-contact-scroll");pane.rows.setMarginEnd(4);
            pane.status.setWrap(true);pane.status.setHalign(Align.CENTER);pane.status.addCssClass("dim-label");
            pane.root.append(pane.status);
            var adjustment=pane.scroll.getVadjustment();
            adjustment.onNotify("value",ignored->{if(scope==value)schedulePrefetch();});
            adjustment.onNotify("upper",ignored->{if(scope==value)schedulePrefetch();});
            adjustment.onNotify("page-size",ignored->{if(scope==value)schedulePrefetch();});
            pages.addNamed(pane.root,value.name());
        }
        pages.setVisibleChildName(scope.name());
        root.append(pages);
        messages.onClicked(()->switchScope(Scope.MESSAGES));
        contacts.onClicked(()->switchScope(Scope.CONTACTS));
        query.onChanged(this::restart);
        query.onActivate(()->{if(open&&!ready&&!query.getText().isBlank()){ready=true;more=true;load();}});
        updateTabs();
    }

    Box header(){return header;}
    Box widget(){return root;}
    boolean isOpen(){return open;}
    void focus(){if(open)query.grabFocus();}

    void open(){open(null);}

    void open(String targetPeer){
        if(conversationOnly&&targetPeer==null)return;
        if(!open||!java.util.Objects.equals(peer,targetPeer)){
            open=false;peer=targetPeer;query.setText("");open=true;
            scope=Scope.MESSAGES;pages.setVisibleChildName(scope.name());updateTabs();restart();
        }
        query.grabFocus();
    }

    void close(){
        if(!open)return;
        open=false;long expected=++generation;ready=false;more=false;jumping=false;
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,GtkMotion.PAGE+40,()->{
            if(!open&&generation==expected){query.setText("");clearResults();for(ResultPane pane:panes.values())GtkWidgets.clear(pane.rows);}
            return false;
        });
    }

    private void switchScope(Scope value){
        if(conversationOnly||scope==value)return;
        boolean forward=value.ordinal()>scope.ordinal();
        scope=value;updateTabs();restart();GtkMotion.slide(pages,value.name(),forward);query.grabFocus();
    }

    private void updateTabs(){
        UiUpdates.css(messages,"spark-selected",scope==Scope.MESSAGES);
        UiUpdates.css(contacts,"spark-selected",scope==Scope.CONTACTS);
    }

    private ResultPane pane(){return java.util.Objects.requireNonNull(panes.get(scope));}

    private void clearResults(){
        ResultPane pane=pane();
        GtkWidgets.clear(pane.rows);seen.clear();cursor=null;offset=0;
        var adjustment=pane.scroll.getVadjustment();adjustment.setValue(adjustment.getLower());
    }

    private void restart(){
        if(!open)return;
        long expected=++generation;
        ready=false;more=false;jumping=false;
        clearResults();
        String text=query.getText().strip();
        if(text.isEmpty()){showStatus(conversationOnly?"Search messages and filenames in this chat":"Search messages or contacts");return;}
        showStatus("Searching…");
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,250,()->{
            if(open&&expected==generation&&!ready){ready=true;more=true;load();}
            return false;
        });
    }

    private void showStatus(String text){
        Label status=pane().status;
        UiUpdates.text(status,text);UiUpdates.visible(status,!text.isBlank());
    }

    private void schedulePrefetch(){
        if(!open||prefetchQueued)return;
        prefetchQueued=true;
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,60,()->{
            prefetchQueued=false;
            if(open&&ready&&more&&!loading){
                var adj=pane().scroll.getVadjustment();
                if(seen.isEmpty()||adj.getUpper()-adj.getPageSize()-adj.getValue()<160)load();
            }
            return false;
        });
    }

    private void load(){
        if(closed.get()||!open||loading||!ready||!more||query.getText().isBlank())return;
        loading=true;
        Request request=new Request(generation,query.getText().strip(),scope,cursor,offset,peer);
        try{
            if(request.scope()==Scope.MESSAGES){
                runtime.getChatService().searchHistory(request.peer(),request.query(),BATCH,request.cursor())
                        .whenComplete((page,error)->{
                            if(error!=null){finishAsync(request,null);return;}
                            if(page==null){finishAsync(request,null);return;}
                            execute(request,()->messageBatch(page));
                        });
            }else execute(request,()->contactBatch(request));
        }catch(RuntimeException error){finishAsync(request,null);}
    }

    private interface LoadBatch{Batch get() throws Exception;}

    private void execute(Request request,LoadBatch loader){
        if(closed.get())return;
        try{
            worker.execute(()->{
                try{finishAsync(request,loader.get());}
                catch(Exception error){finishAsync(request,null);}
            });
        }catch(RuntimeException error){finishAsync(request,null);}
    }

    private Batch messageBatch(HistorySearchPage page) throws Exception{
        var result=new ArrayList<Result>();
        for(var hit:page.hits()){
            String name=runtime.getPeerLabel(hit.peerId());
            String preview=(hit.outgoing()?"You: ":"")+(hit.fileName()==null?"":hit.fileName()+" · ")+hit.preview();
            result.add(new Result(hit.peerId(),name,preview,DATE.format(Instant.ofEpochMilli(hit.createdAt())),
                    hit.messageId(),avatars.peer(runtime,hit.peerId(),name)));
        }
        return new Batch(List.copyOf(result),page.next(),page.next()!=null,0);
    }

    private Batch contactBatch(Request request) throws Exception{
        var found=runtime.getContactService().getContacts(request.query(),BATCH+1,request.offset());
        var result=new ArrayList<Result>();
        for(var entry:found.subList(0,Math.min(BATCH,found.size()))){
            result.add(new Result(entry.nodeId(),entry.label(),entry.directlyConnected()?"Directly connected":"Contact",
                    "",null,avatars.peer(runtime,entry.nodeId(),entry.label())));
        }
        return new Batch(List.copyOf(result),null,found.size()>BATCH,request.offset()+result.size());
    }

    private void finishAsync(Request request,Batch batch){
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
            loading=false;
            if(closed.get()||!open)return false;
            if(request.generation()!=generation){load();return false;}
            if(batch==null){more=false;showStatus("Search unavailable. Change the query to retry.");return false;}
            cursor=batch.next();offset=batch.offset();more=batch.more();
            for(Result result:batch.results()){
                String key=result.messageId()==null?result.peer():result.messageId();
                if(seen.add(key))addResult(result);
            }
            showStatus(seen.isEmpty()?(more?"Searching…":"No results found"):"");
            schedulePrefetch();
            return false;
        });
    }

    private void addResult(Result result){
        Button button=new Button();button.addCssClass("spark-sidebar-row");button.setHexpand(true);
        Box line=new Box(Orientation.HORIZONTAL,8);
        AvatarView avatar=new AvatarView(40);avatar.setImage(result.avatar());line.append(avatar.widget());
        Box details=new Box(Orientation.VERTICAL,3);details.setHexpand(true);
        Box heading=new Box(Orientation.HORIZONTAL,4);
        Label name=compact(result.label());name.addCssClass("heading");name.setHexpand(true);heading.append(name);
        if(!result.date().isBlank()){Label date=new Label(result.date());date.addCssClass("dim-label");date.addCssClass("caption");heading.append(date);}
        details.append(heading);
        Label preview=compact(result.detail().replaceAll("\\s+"," "));
        preview.addCssClass("dim-label");details.append(preview);line.append(details);
        button.setChild(line);
        button.setTooltipText(result.label()+"\n"+result.detail());
        long expected=generation;
        button.onClicked(()->{if(expected==generation)activate(result);});
        pane().rows.append(button);
    }

    private static Label compact(String text){
        Label label=new Label(text);label.setHalign(Align.START);label.setWidthChars(1);
        label.setEllipsize(EllipsizeMode.END);return label;
    }

    private void activate(Result result){
        if(!open||jumping||!canSelect.getAsBoolean())return;
        if(result.messageId()==null){select.accept(new ChatSidebar.Row(result.peer(),result.label(),"Contact"));return;}
        jumping=true;
        long expected=generation;
        try{
            worker.execute(()->{
                GtkPanels.Jump target=null;
                try{
                    var found=runtime.getChatService().historyOffset(result.peer(),result.messageId());
                    if(found.isPresent())target=new GtkPanels.Jump(result.peer(),result.label(),(found.getAsInt()/50)*50,result.messageId());
                }catch(Exception ignored){}
                GtkPanels.Jump resolved=target;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                    if(!open||closed.get()||expected!=generation)return false;
                    jumping=false;
                    if(resolved==null)showStatus("Message no longer available.");
                    else if(canSelect.getAsBoolean())jump.accept(resolved);
                    return false;
                });
            });
        }catch(RuntimeException error){jumping=false;showStatus("Could not open message.");}
    }
}
