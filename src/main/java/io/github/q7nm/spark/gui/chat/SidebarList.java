package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.UiUpdates;
import io.github.q7nm.spark.gui.widgets.ConnectionRoute;

import io.github.q7nm.spark.gui.chat.ChatSidebar.Row;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import org.gnome.glib.GLib;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Widget;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

final class SidebarList {
    private final String mode;
    private final Box listing=new Box(Orientation.VERTICAL,6);
    private final Box rows=new Box(Orientation.VERTICAL,0);
    private final Label empty=new Label("Loading…");
    private final ScrolledWindow scroll=new ScrolledWindow();
    private final LinkedHashMap<String,Slot> views=new LinkedHashMap<>();
    private boolean initialized;
    private Set<String> typingPeers=Set.of();

    private static final class Slot {
        final SidebarRow row;
        final Revealer wrapper=new Revealer();
        boolean retiring;
        long generation;
        Slot(boolean contact){
            row=new SidebarRow(contact);
            wrapper.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
            wrapper.setTransitionDuration(GtkMotion.PAGE);
            Box spacing=new Box(Orientation.VERTICAL,0);
            spacing.setMarginBottom(4);
            spacing.append(row.button);
            wrapper.setChild(spacing);
        }
    }

    SidebarList(String mode){
        this.mode=mode;
        listing.setMarginStart(8);listing.setMarginEnd(8);
        empty.addCssClass("dim-label");empty.setWrap(true);
        empty.setMarginTop(32);empty.setMarginBottom(24);
        listing.append(rows);listing.append(empty);
        scroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        scroll.setOverlayScrolling(false);scroll.setVexpand(true);scroll.setHexpand(true);
        scroll.setChild(listing);
    }

    ScrolledWindow widget(){return scroll;}
    boolean nearBottom(){
        var value=scroll.getVadjustment();
        return scroll.getMapped()&&value.getPageSize()>0&&value.getUpper()-value.getPageSize()-value.getValue()<=160;
    }
    void onScroll(Runnable callback){scroll.getVadjustment().onNotify("value",ignored->callback.run());}
    void resetScroll(){var value=scroll.getVadjustment();value.setValue(value.getLower());}
    void prepend(Widget widget){listing.prepend(widget);}
    void setActionsEnabled(boolean enabled){
        for(Slot slot:views.values())UiUpdates.sensitive(slot.row.button,enabled&&!slot.retiring);
    }
    void select(String peer){
        for(var entry:views.entrySet()) {
            UiUpdates.css(entry.getValue().row.button,"spark-selected",Objects.equals(peer,entry.getKey()));
        }
    }
    void updateConnections(Map<String,ConnectionRoute> states){
        for(var entry:views.entrySet()){
            Slot slot=entry.getValue();
            if(!slot.retiring)slot.row.connection(states.get(entry.getKey()));
        }
    }

    void updateTyping(Set<String> peers){
        if("CONTACTS".equals(mode)||typingPeers.equals(peers))return;
        typingPeers=peers;
        for(var entry:views.entrySet()){
            Slot slot=entry.getValue();
            if(!slot.retiring)slot.row.setTyping(peers.contains(entry.getKey()));
        }
    }

    private void retire(String id,Slot slot){
        if(slot.retiring)return;
        if(!rows.getMapped()){
            rows.remove(slot.wrapper);views.remove(id);return;
        }
        slot.retiring=true;
        long generation=++slot.generation;
        UiUpdates.sensitive(slot.row.button,false);
        UiUpdates.reveal(slot.wrapper,false);
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,GtkMotion.PAGE+40,()->{
            if(slot.retiring&&slot.generation==generation&&views.get(id)==slot){
                if(Objects.equals(slot.wrapper.getParent(),rows))rows.remove(slot.wrapper);
                views.remove(id);
            }
            return false;
        });
    }
    void render(List<Row> data,String selected,Consumer<Row> action,boolean enabled){
        var ids=new HashSet<String>();
        for(Row row:data)ids.add(row.peerId());
        for(String id:new ArrayList<>(views.keySet())){
            if(!ids.contains(id))retire(id,Objects.requireNonNull(views.get(id)));
        }
        Widget previous=null;
        for(Row row:data){
            Slot slot=views.get(row.peerId());
            if(slot==null){
                slot=new Slot("CONTACTS".equals(mode));
                views.put(row.peerId(),slot);
                if(!initialized||!rows.getMapped()){
                    slot.wrapper.setTransitionDuration(0);
                    UiUpdates.reveal(slot.wrapper,true);
                    slot.wrapper.setTransitionDuration(GtkMotion.PAGE);
                }
                rows.insertChildAfter(slot.wrapper,previous);
            }
            if(slot.retiring){slot.retiring=false;slot.generation++;}
            slot.row.setTyping(typingPeers.contains(row.peerId()));
            slot.row.update(row,action);
            UiUpdates.sensitive(slot.row.button,enabled);
            if(!Objects.equals(slot.wrapper.getPrevSibling(),previous))rows.reorderChildAfter(slot.wrapper,previous);
            previous=slot.wrapper;
            UiUpdates.reveal(slot.wrapper,true);
        }
        select(selected);
        empty.setText(switch(mode){
            case "CONTACTS"->"No matching contacts";
            case "ARCHIVE"->"No archived conversations";
            default->"No conversations yet";
        });
        UiUpdates.visible(empty,data.isEmpty());
        initialized=true;
    }
}
