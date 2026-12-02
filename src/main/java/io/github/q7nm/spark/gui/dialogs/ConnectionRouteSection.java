package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.app.AppEvent;
import io.github.q7nm.spark.app.profile.ProfileDetails;
import io.github.q7nm.spark.gui.widgets.AvatarView;
import io.github.q7nm.spark.gui.widgets.ConnectionRoute;
import io.github.q7nm.spark.gui.widgets.FormFields;
import io.github.q7nm.spark.gui.widgets.PeerAvatarCache;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import io.github.q7nm.spark.gui.widgets.UiUpdates;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Window;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.github.q7nm.spark.gui.widgets.GtkWidgets.clear;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.closeOnEscape;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.copyableLabel;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.scroll;

final class ConnectionRouteSection {
    private record Participant(String id,String name,String role,byte[] avatar,ProfileDetails self) {
        @Override public boolean equals(Object other){
            return other instanceof Participant p&&id.equals(p.id)&&name.equals(p.name)
                    &&role.equals(p.role)&&Arrays.equals(avatar,p.avatar)&&Objects.equals(self,p.self);
        }
        @Override public int hashCode(){return Objects.hash(id,name,role,Arrays.hashCode(avatar),self);}
    }
    private record View(ConnectionRoute route,List<Participant> people){}

    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final String peer;
    private final Box people=new Box(Orientation.VERTICAL,4);
    private final Label state=label("Checking…"),note=label("");
    private final PeerAvatarCache images=new PeerAvatarCache(80);
    private View last;
    private final AtomicBoolean dirty=new AtomicBoolean(true);
    private final AtomicBoolean labelsDirty=new AtomicBoolean(true);
    private boolean pending;
    private Window profileWindow;

    ConnectionRouteSection(GtkPanels.Panel panel,NodeRuntime runtime,ExecutorService worker,String peer,Box card){
        this.panel=panel;this.runtime=runtime;this.worker=worker;this.peer=peer;
        state.addCssClass("heading");
        note.addCssClass("dim-label");note.addCssClass("caption");
        Box summary=new Box(Orientation.VERTICAL,4);
        summary.append(state);summary.append(note);
        FormFields.append(card,summary);
        FormFields.append(card,people);
        people.setVisible(false);
    }

    void start(){
        Runnable unsubscribe=runtime.subscribe(event->{
            if(event instanceof AppEvent.ProfileChanged||event instanceof AppEvent.DirectoryChanged){
                labelsDirty.set(true);
                dirty.set(true);
            }else if(event instanceof AppEvent.RoutesChanged||event instanceof AppEvent.NetworkChanged){
                dirty.set(true);
            }
        });
        refresh();
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,1000,()->{
            if(panel.closed){unsubscribe.run();return false;}
            refresh();return true;
        });
    }

    private void refresh(){
        if(panel.closed||pending||panel.busy||!dirty.getAndSet(false))return;
        pending=true;
        View previous=last;
        boolean reloadLabels=labelsDirty.getAndSet(false);
        try{
            worker.execute(()->{
                View result;
                try{result=read(previous,reloadLabels);}catch(Exception failure){result=null;}
                View next=result;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                    pending=false;
                    if(!panel.closed){
                        if(next==null){
                            last=null;clear(people);people.setVisible(false);
                            UiUpdates.text(state,"Connection unknown");
                            UiUpdates.css(state,"success",false);
                            UiUpdates.css(state,"warning",false);
                            UiUpdates.css(state,"error",false);
                            UiUpdates.text(note,"Could not read the route.");
                        }else if(!next.equals(last)){
                            last=next;render(next);
                        }
                    }
                    return false;
                });
            });
        }catch(RejectedExecutionException failure){pending=false;}
    }

    private View read(View previous,boolean reloadLabels) throws Exception {
        ConnectionRoute route=ConnectionRoute.read(runtime,peer);
        if(!reloadLabels&&previous!=null&&route.path().equals(previous.route().path()))
            return new View(route,previous.people());
        List<Participant> rows=new ArrayList<>();
        for(int i=0;i<route.path().size();i++){
            String id=route.path().get(i);
            String role=i==0?"You":i==route.path().size()-1?"Recipient":"Relay "+i;
            String name;
            ProfileDetails self=null;
            byte[] avatar;
            if(i==0){
                name=runtime.getProfileName();
                if(name==null||name.isBlank())name="Your profile";
                self=runtime.getProfileService().get();
                avatar=images.self(runtime,id,name);
            }else{
                name=runtime.getPeerLabel(id);
                if(name==null||name.isBlank()||name.equals(id))name="Node "+id.substring(0,12);
                avatar=images.peer(runtime,id,name);
            }
            rows.add(new Participant(id,name,role,avatar,self));
        }
        return new View(route,List.copyOf(rows));
    }

    private void render(View view){
        view.route().apply(state);
        UiUpdates.text(note,view.route().explanation());
        clear(people);
        people.setVisible(!view.people().isEmpty());
        for(Participant person:view.people()){
            Button button=new Button();
            button.addCssClass("spark-list-action");
            Box row=new Box(Orientation.HORIZONTAL,10);
            AvatarView avatar=new AvatarView(40);
            avatar.setImage(person.avatar());
            row.append(avatar.widget());
            Box labels=new Box(Orientation.VERTICAL,3);
            labels.setHexpand(true);
            Label name=label(person.name());name.addCssClass("heading");
            Label role=label(person.role()+" · "+person.id().substring(0,12));
            role.addCssClass("caption");role.addCssClass("dim-label");
            labels.append(name);labels.append(role);row.append(labels);
            row.append(SparkIcons.create(SparkIcons.Kind.RIGHT));
            button.setChild(row);
            button.onClicked(()->showProfile(person));
            people.append(button);
        }
    }

    private void showProfile(Participant person){
        if(panel.closed||panel.busy)return;
        if(profileWindow!=null){profileWindow.present();return;}
        Window window=new Window();
        profileWindow=window;
        window.setTitle("Node profile");
        window.setTransientFor(panel.window);
        window.setDestroyWithParent(true);
        window.setModal(true);
        window.setDefaultSize(420,420);
        Box body=new Box(Orientation.VERTICAL,12);
        body.setMarginStart(16);body.setMarginEnd(16);
        body.setMarginTop(16);body.setMarginBottom(16);
        body.addCssClass("spark-dialog");
        if(person.self()!=null){
            AvatarView avatar=new AvatarView(72);avatar.setImage(person.avatar());
            body.append(avatar.widget());
            Label name=label(person.name());name.addCssClass("title-2");name.setHalign(Align.CENTER);body.append(name);
            if(person.self().status()!=null)body.append(label(person.self().status()));
            if(person.self().description()!=null)body.append(label(person.self().description()));
        }else{
            RemoteProfileView remote=new RemoteProfileView(person.id(),person.name());
            body.append(remote.widget());remote.update(runtime.observePeerProfile(person.id()));
            // Explicit profile opening may refresh shared details using the existing privacy-aware API.
            try{
                worker.execute(()->{
                    try{
                        if(runtime.getBlockedPeers().contains(person.id()))return;
                        runtime.requestPeerProfile(person.id()).whenComplete((result,error)->
                                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                                    if(error==null&&!panel.closed&&profileWindow==window)
                                        remote.update(runtime.observePeerProfile(person.id()));
                                    return false;
                                }));
                    }catch(RuntimeException ignored){}
                });
            }catch(RejectedExecutionException ignored){}
        }
        Label title=label("Node ID");title.addCssClass("dim-label");body.append(title);
        Label id=copyableLabel(person.id());id.addCssClass("monospace");body.append(id);
        Button copy=Button.withLabel("Copy Node ID");
        copy.onClicked(()->copy.getClipboard().setText(person.id()));body.append(copy);
        Button close=Button.withLabel("Back");close.onClicked(window::close);body.append(close);
        window.setChild(scroll(body));
        window.onCloseRequest(()->{profileWindow=null;return false;});
        closeOnEscape(window);
        window.present();
    }
}
