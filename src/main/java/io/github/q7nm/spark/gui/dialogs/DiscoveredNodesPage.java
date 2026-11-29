package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.widgets.FormFields;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.peer.DirectoryEntry;
import org.gnome.glib.GLib;
import org.gnome.gtk.*;
import org.gnome.pango.EllipsizeMode;
import java.util.List;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

final class DiscoveredNodesPage {
    private static final int PAGE_SIZE=30;
    private record Request(String query,int offset){}
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final Consumer<DirectoryEntry> selected;
    private final Box root=new Box(Orientation.VERTICAL,12);
    private final Box rows=new Box(Orientation.VERTICAL,0);
    private final Entry search=FormFields.input("","Search by name or Node ID",256);
    private final Label status=label(""),page=label("");
    private final Button previous=new Button(),next=new Button();
    private final LinkedHashMap<String,NodeRow> views=new LinkedHashMap<>();
    private static CssProvider styles;
    private List<DirectoryEntry> renderedEntries=List.of();
    private Request rendered;
    private int offset;
    private long revision;
    private boolean active,loading,more;

    DiscoveredNodesPage(GtkPanels.Panel panel,NodeRuntime runtime,ExecutorService worker,Runnable back,Consumer<DirectoryEntry> selected){
        this.panel=panel;this.runtime=runtime;this.worker=worker;this.selected=selected;
        installStyle(panel.window);
        Box header=new Box(Orientation.HORIZONTAL,8);
        Button returnButton=new Button();returnButton.addCssClass("flat");
        returnButton.setChild(SparkIcons.create(SparkIcons.Kind.LEFT));
        returnButton.setTooltipText("Back to new contact");
        returnButton.onClicked(()->{leave();back.run();});
        header.append(returnButton);
        Label title=label("Discovered nodes");title.addCssClass("title-1");title.setHexpand(true);
        header.append(title);root.append(header);
        root.append(search);
        Label description=label("Choose a known node to fill in its Node ID.");
        description.addCssClass("dim-label");root.append(description);
        ScrolledWindow scroll=new ScrolledWindow();
        scroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        scroll.setOverlayScrolling(false);scroll.setSizeRequest(-1,240);
        scroll.setVexpand(true);rows.addCssClass("spark-form-card");
        scroll.setChild(rows);root.append(scroll);
        status.addCssClass("dim-label");status.setVisible(false);root.append(status);
        Box controls=new Box(Orientation.HORIZONTAL,8);
        previous.setChild(SparkIcons.create(SparkIcons.Kind.LEFT));previous.setTooltipText("Previous page");
        next.setChild(SparkIcons.create(SparkIcons.Kind.RIGHT));next.setTooltipText("Next page");
        previous.addCssClass("flat");next.addCssClass("flat");
        page.setHexpand(true);page.setHalign(Align.CENTER);
        controls.append(previous);controls.append(page);controls.append(next);root.append(controls);
        previous.onClicked(()->{offset=Math.max(0,offset-PAGE_SIZE);revision++;load();});
        next.onClicked(()->{if(more){offset+=PAGE_SIZE;revision++;load();}});
        search.onChanged(()->{
            offset=0;
            long expected=++revision;
            updateControls();
            GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,180,()->{
                if(active&&expected==revision)load();
                return false;
            });
        });
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,3000,()->{
            if(panel.closed)return false;
            if(active)load();
            return true;
        });
    }

    Box widget(){return root;}

    void enter(){
        active=true;revision++;
        search.grabFocus();load();
    }

    private void leave(){
        active=false;revision++;
    }

    private Request request(){return new Request(search.getText(),offset);}

    private void load(){
        if(!active||panel.closed||loading)return;
        loading=true;
        Request requested=request();
        updateControls();
        if(rendered==null){status.setText("Finding nodes…");status.setVisible(true);}
        try{
            worker.execute(()->{
                try{
                    List<DirectoryEntry> result=runtime.getContactService().searchDiscovered(requested.query(),PAGE_SIZE+1,requested.offset());
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{finish(requested,result);return false;});
                }catch(Exception error){
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{failed(requested);return false;});
                }
            });
        }catch(RuntimeException error){failed(requested);}
    }

    private void failed(Request requested){
        loading=false;
        if(panel.closed||!active)return;
        if(!requested.equals(request())){load();return;}
        status.setText("Could not load discovered nodes.");status.setVisible(true);
        updateControls();
    }

    private void finish(Request requested,List<DirectoryEntry> result){
        loading=false;
        if(panel.closed||!active)return;
        if(!requested.equals(request())){load();return;}
        if(result.isEmpty()&&offset>0){offset=Math.max(0,offset-PAGE_SIZE);load();return;}
        more=result.size()>PAGE_SIZE;
        List<DirectoryEntry> visible=List.copyOf(result.subList(0,Math.min(PAGE_SIZE,result.size())));
        boolean changed=!requested.equals(rendered)||!visible.equals(renderedEntries);
        boolean newPage=!requested.equals(rendered);
        rendered=requested;renderedEntries=visible;
        if(changed){
            renderRows(visible);
            if(newPage&&!visible.isEmpty())GtkMotion.fadeIn(rows,GtkMotion.SHORT);
        }
        status.setText(visible.isEmpty()?"No matching nodes.":"");
        status.setVisible(visible.isEmpty());
        updateControls();
    }

    private void updateControls(){
        boolean current=Objects.equals(rendered,request());
        previous.setSensitive(current&&offset>0);
        next.setSensitive(current&&more);
        page.setText(Integer.toString(offset/PAGE_SIZE+1));
        rows.setSensitive(current);
    }

    private void renderRows(List<DirectoryEntry> entries){
        var ids=new HashSet<String>();
        for(DirectoryEntry entry:entries)ids.add(entry.nodeId());
        var iterator=views.entrySet().iterator();
        while(iterator.hasNext()){
            var item=iterator.next();
            if(!ids.contains(item.getKey())){
                rows.remove(item.getValue().button);iterator.remove();
            }
        }
        Widget previousRow=null;
        for(DirectoryEntry entry:entries){
            NodeRow row=views.get(entry.nodeId());
            if(row==null){
                row=new NodeRow();
                views.put(entry.nodeId(),row);
                rows.insertChildAfter(row.button,previousRow);
            }
            row.update(entry);
            if(!Objects.equals(row.button.getPrevSibling(),previousRow))
                rows.reorderChildAfter(row.button,previousRow);
            previousRow=row.button;
        }
    }

    private final class NodeRow {
        final Button button=new Button();
        private final Label name=new Label("");
        private final Label info=label("");
        private DirectoryEntry entry;

        NodeRow(){
            button.addCssClass("spark-discovery-row");button.setHexpand(true);
            Box line=new Box(Orientation.HORIZONTAL,10);
            line.append(SparkIcons.create(SparkIcons.Kind.NETWORK));
            Box details=new Box(Orientation.VERTICAL,4);details.setHexpand(true);
            name.setHalign(Align.START);name.setWidthChars(1);name.setEllipsize(EllipsizeMode.END);
            name.addCssClass("heading");details.append(name);
            info.addCssClass("dim-label");details.append(info);line.append(details);
            line.append(SparkIcons.create(SparkIcons.Kind.RIGHT));
            button.setChild(line);
            button.onClicked(()->{
                if(entry==null||!active||panel.closed||panel.busy||!Objects.equals(rendered,request()))return;
                leave();selected.accept(entry);
            });
        }

        void update(DirectoryEntry value){
            if(value.equals(entry))return;
            entry=value;
            name.setText(value.label());
            String id=value.nodeId();
            String shortId=id.length()>18?id.substring(0,8)+"…"+id.substring(id.length()-8):id;
            info.setText((value.directlyConnected()?"Directly connected":"Known node")+" · "+shortId);
            button.setTooltipText(value.label()+"\n"+id);
        }
    }

    private static void installStyle(Window window){
        if(styles!=null)return;
        styles=new CssProvider();
        styles.loadFromString("""
                .spark-discovery-row {
                    border: none;
                    box-shadow: none;
                    background-image: none;
                    background-color: transparent;
                    border-radius: 8px;
                    padding: 10px 12px;
                    transition: background-color 160ms ease-out;
                }
                .spark-discovery-row:hover { background-color: alpha(currentColor, 0.075); }
                .spark-discovery-row:active { background-color: alpha(currentColor, 0.15); }
                """);
        Gtk.styleContextAddProviderForDisplay(window.getDisplay(),styles,600);
    }
}
