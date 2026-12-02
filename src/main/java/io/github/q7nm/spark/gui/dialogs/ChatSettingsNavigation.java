package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.widgets.AvatarView;
import io.github.q7nm.spark.gui.widgets.FormFields;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Stack;
import org.gnome.gtk.ScrolledWindow;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

import static io.github.q7nm.spark.gui.widgets.GtkWidgets.clear;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.scroll;

final class ChatSettingsNavigation {
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final String peer;
    private final Stack pages;
    private ScrolledWindow profileScroll;
    private final Box profile=new Box(Orientation.VERTICAL,12);
    private ConnectionRouteSection route;
    private long profileGeneration;

    ChatSettingsNavigation(GtkPanels.Panel panel,NodeRuntime runtime,ExecutorService worker,String peer){
        this.panel=panel;this.runtime=runtime;this.worker=worker;this.peer=peer;
        pages=panel.chatPages;
        panel.navigateBack=this::back;
    }

    void openRoute(){
        if(panel.closed||panel.busy||!current("settings"))return;
        if(route==null){
            Box content=body();
            Box card=FormFields.card();content.append(card);
            pages.addNamed(page("Connection route",content),"route");
            route=new ConnectionRouteSection(panel,runtime,worker,peer,card,
                    ()->current("route"),this::openProfile);
            GtkMotion.slide(pages,"route",true);
            route.start();
        }else{
            GtkMotion.slide(pages,"route",true);
            route.refresh();
        }
    }

    private boolean current(String page){return page.equals(pages.getVisibleChildName());}

    private boolean back(){
        if(current("settings"))return false;
        if(panel.closed||panel.busy)return true;
        if(current("profile")){
            profileGeneration++;
            GtkMotion.slide(pages,"route",false);
            route.refresh();
        }else GtkMotion.slide(pages,"settings",false);
        return true;
    }

    private Box body(){
        Box body=new Box(Orientation.VERTICAL,12);
        inset(body);
        return body;
    }

    private static void inset(Box body){
        body.setMarginStart(16);body.setMarginEnd(16);
        body.setMarginTop(14);body.setMarginBottom(16);
        body.addCssClass("spark-dialog");
    }

    private Box page(String title,Box content){
        Box page=new Box(Orientation.VERTICAL,0);
        Box bar=new Box(Orientation.HORIZONTAL,8);
        bar.setMarginStart(12);bar.setMarginEnd(12);bar.setMarginTop(8);bar.setMarginBottom(8);
        Button back=new Button();
        back.addCssClass("flat");
        back.setChild(SparkIcons.create(SparkIcons.Kind.LEFT));
        back.setTooltipText("Back");
        back.onClicked(()->back());
        Label heading=label(title);
        heading.addCssClass("heading");
        heading.setHexpand(true);heading.setHalign(Align.CENTER);
        Box balance=new Box(Orientation.HORIZONTAL,0);
        balance.setSizeRequest(36,-1);
        bar.append(back);bar.append(heading);bar.append(balance);
        page.append(bar);
        ScrolledWindow viewport=scroll(content);
        if(content==profile)profileScroll=viewport;
        page.append(viewport);
        return page;
    }

    private void openProfile(ConnectionRouteSection.Participant person){
        if(panel.closed||panel.busy||!current("route"))return;
        long expected=++profileGeneration;
        clear(profile);
        if(profile.getParent()==null){
            inset(profile);
            profile.addCssClass("spark-chat-settings");
            pages.addNamed(page("Node profile",profile),"profile");
        }
        if(person.self()!=null){
            AvatarView avatar=new AvatarView(72);
            avatar.setImage(person.avatar());
            Label status=label(person.self().status()==null?"":person.self().status());
            status.addCssClass("dim-label");
            status.setVisible(!status.getText().isBlank());
            Label description=label(person.self().description()==null?"":person.self().description());
            description.setVisible(!description.getText().isBlank());
            profile.append(ProfileIdentityView.header(avatar,person.name(),status,description));
        }else{
            RemoteProfileView remote=new RemoteProfileView(person.id(),person.name());
            profile.append(remote.widget());
            remote.update(runtime.observePeerProfile(person.id()));
            try{
                worker.execute(()->{
                    try{
                        if(runtime.getBlockedPeers().contains(person.id()))return;
                        runtime.requestPeerProfile(person.id()).whenComplete((result,error)->
                                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                                    if(error==null&&!panel.closed&&current("profile")&&expected==profileGeneration)
                                        remote.update(runtime.observePeerProfile(person.id()));
                                    return false;
                                }));
                    }catch(RuntimeException ignored){}
                });
            }catch(RejectedExecutionException ignored){}
        }
        Label heading=label("Identity");
        heading.addCssClass("heading");
        profile.append(heading);
        Box card=FormFields.card();
        Label role=label(person.role());
        role.addCssClass("dim-label");
        FormFields.append(card,role);
        FormFields.append(card,ProfileIdentityView.nodeIdRow(person.id()));
        profile.append(card);
        profileScroll.getVadjustment().setValue(0);
        GtkMotion.slide(pages,"profile",true);
    }
}
