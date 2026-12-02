package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.gui.widgets.FormFields;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import io.github.q7nm.spark.peer.DirectoryEntry;
import io.github.q7nm.spark.storage.messaging.MessageStorage.ConversationState;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import java.util.concurrent.ExecutorService;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

final class ChatSettingsDialog {
    private record View(DirectoryEntry entry,boolean blocked,boolean muted,ConversationState state){}
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final String peer;
    private final Runnable changed;
    private RemoteProfileView remote;

    ChatSettingsDialog(GtkPanels.Panel panel,NodeRuntime runtime,ExecutorService worker,String peer,Runnable changed){
        this.panel=panel;this.runtime=runtime;this.worker=worker;this.peer=peer;this.changed=changed;
    }

    void show(){
        FormFields.install(panel.window);
        panel.window.setDefaultSize(480,640);
        panel.body.addCssClass("spark-chat-settings");
        panel.body.setMarginStart(16);panel.body.setMarginEnd(16);
        panel.body.setSpacing(12);
        panel.run(()->new View(runtime.getContactService().getEntry(peer),runtime.getBlockedPeers().contains(peer),
                runtime.getNotificationService().mutedPeers().contains(peer),runtime.getChatService().conversationState(peer)),this::build);
    }

    private void build(View view){
        DirectoryEntry entry=view.entry();
        remote=new RemoteProfileView(peer,entry.label());
        panel.body.append(remote.widget());remote.update(runtime.observePeerProfile(peer));
        Box identity=section("Identity");
        Box idRow=new Box(Orientation.VERTICAL,5);
        Label heading=label("Node ID");heading.addCssClass("dim-label");
        Box idLine=new Box(Orientation.HORIZONTAL,8);
        Label id=copyableLabel(peer);id.addCssClass("monospace");id.setHexpand(true);
        Button copy=new Button();copy.setChild(SparkIcons.create(SparkIcons.Kind.COPY));
        copy.addCssClass("spark-chat-action");copy.setTooltipText("Copy Node ID");
        copy.onClicked(()->copy.getClipboard().setText(peer));
        idLine.append(id);idLine.append(copy);idRow.append(heading);idRow.append(idLine);
        FormFields.append(identity,idRow);
        ChatSettingsNavigation navigation=new ChatSettingsNavigation(panel,runtime,worker,peer);
        Box routeCard=section("Connection");
        action(routeCard,SparkIcons.Kind.RELAY,"Connection route",false,navigation::openRoute);

        Box contact=section("Contact");
        Entry nickname=FormFields.entry(contact,"Local nickname",entry.nickname(),"Optional nickname",64);
        Box network=section("Manual connection");
        Entry host=FormFields.entry(network,"Manual address",entry.manualHost(),"Automatic if empty",255);
        Entry port=FormFields.entry(network,"TCP port",entry.manualPort()==null?"":entry.manualPort().toString(),
                Integer.toString(NetworkLimits.DEFAULT_PORT),5);
        Button save=Button.withLabel(entry.contact()?"Save contact":"Add contact");
        save.addCssClass("suggested-action");save.setHalign(Align.END);
        save.onClicked(()->save(nickname,host,port));panel.body.append(save);

        Box conversation=section("Conversation");
        action(conversation,SparkIcons.Kind.BELL,view.muted()?"Unmute notifications":"Mute notifications",false,()->
                panel.run(()->{runtime.getNotificationService().setMuted(peer,!view.muted());return null;},ignored->done()));
        action(conversation,SparkIcons.Kind.PIN,view.state()==ConversationState.PINNED?"Unpin chat":"Pin chat",false,()->
                panel.stage(()->runtime.getChatService().setConversationState(peer,
                        view.state()==ConversationState.PINNED?ConversationState.NORMAL:ConversationState.PINNED),ignored->done()));
        action(conversation,SparkIcons.Kind.ARCHIVE,view.state()==ConversationState.ARCHIVED?"Unarchive chat":"Archive chat",false,()->
                panel.stage(()->runtime.getChatService().setConversationState(peer,
                        view.state()==ConversationState.ARCHIVED?ConversationState.NORMAL:ConversationState.ARCHIVED),ignored->done()));

        Box danger=section("Privacy and history");
        action(danger,SparkIcons.Kind.PRIVACY,view.blocked()?"Unblock":"Block…",!view.blocked(),()->ask(
                view.blocked()?"Unblock this peer?":"Block messages from this peer?",
                view.blocked()?"Unblock":"Block",()->panel.run(()->{runtime.setBlocked(peer,!view.blocked());return null;},ignored->done())));
        if(entry.contact())action(danger,SparkIcons.Kind.CONTACTS,"Remove contact…",true,()->ask(
                "Remove contact? History is retained.","Remove",()->panel.run(()->{runtime.getContactService().removeContact(peer);return null;},ignored->done())));
        action(danger,SparkIcons.Kind.TRASH,"Clear local history…",true,()->ask(
                "Permanently clear local history? This cannot be undone.","Clear history",()->
                        panel.stage(()->runtime.getChatService().clearHistory(peer,true),ignored->done())));
        GtkMotion.fadeIn(panel.body,GtkMotion.SHORT);
        if(!view.blocked())refreshProfile();
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,3000,()->{
            if(panel.closed)return false;
            remote.update(runtime.observePeerProfile(peer));return true;
        });
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,15000,()->{
            if(panel.closed)return false;
            if(!panel.busy&&!runtime.getBlockedPeers().contains(peer))refreshProfile();
            return true;
        });
    }

    private Box section(String name){
        Label title=label(name);title.addCssClass("heading");panel.body.append(title);
        Box card=FormFields.card();panel.body.append(card);return card;
    }

    private void action(Box card,SparkIcons.Kind icon,String title,boolean destructive,Runnable operation){
        Button button=new Button();button.addCssClass("spark-chat-action");button.addCssClass("spark-chat-setting-action");
        if(destructive)button.addCssClass("destructive-action");
        Box line=new Box(Orientation.HORIZONTAL,10);
        line.append(SparkIcons.create(icon));Label name=label(title);name.setHexpand(true);line.append(name);
        line.append(SparkIcons.create(SparkIcons.Kind.RIGHT));
        button.setChild(line);
        button.onClicked(()->{if(!panel.closed&&!panel.busy)operation.run();});
        FormFields.append(card,button);
    }

    private void save(Entry nickname,Entry host,Entry port){
        if(panel.closed||panel.busy)return;
        String n=nickname.getText(),h=host.getText().strip(),p=port.getText().strip();
        Integer number;
        try{
            number=h.isEmpty()?null:p.isEmpty()?NetworkLimits.DEFAULT_PORT:Integer.valueOf(p);
            if(h.isEmpty()&&!p.isEmpty()||number!=null&&(number<1||number>65535)
                    ||h.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c)))throw new IllegalArgumentException();
        }catch(IllegalArgumentException error){panel.status.setText("Invalid address or port.");return;}
        panel.run(()->{
            var service=runtime.getContactService();
            if(service.getEntry(peer).contact())service.renameContact(peer,n);else service.addContact(peer,n);
            service.setManualAddress(peer,h.isEmpty()?null:h,number);
            if(!runtime.getBlockedPeers().contains(peer)){
                try{service.resolveContact(peer);}catch(RuntimeException ignored){}
            }
            return null;
        },ignored->done());
    }

    private void ask(String prompt,String accept,Runnable action){
        if(panel.closed||panel.busy)return;
        confirm(panel.window,prompt,accept,()->{if(!panel.closed&&!panel.busy)action.run();});
    }

    private void done(){changed.run();panel.close();}

    private void refreshProfile(){
        if(panel.closed||panel.profilePending)return;
        panel.profilePending=true;
        try{
            worker.execute(()->{
                try{
                    runtime.requestPeerProfile(peer).whenComplete((result,error)->GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                        panel.profilePending=false;
                        if(!panel.closed&&error==null)remote.update(runtime.observePeerProfile(peer));
                        return false;
                    }));
                }catch(RuntimeException error){
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{panel.profilePending=false;return false;});
                }
            });
        }catch(RuntimeException error){panel.profilePending=false;}
    }
}
