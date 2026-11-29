package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import io.github.q7nm.spark.peer.DirectoryEntry;
import org.gnome.gtk.*;
import java.util.Locale;
import java.util.function.Consumer;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

final class AddContactDialog {
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Consumer<DirectoryEntry> saved;
    private final Runnable browse;

    AddContactDialog(GtkPanels.Panel panel,NodeRuntime runtime,Consumer<DirectoryEntry> saved,Runnable browse){
        this.panel=panel;this.runtime=runtime;this.saved=saved;this.browse=browse;
    }

    void show(String peerId,boolean browseAvailable){
        Box body=panel.body;
        body.setSpacing(12);
        Label title=label("New contact");
        title.addCssClass("title-1");
        body.append(title);
        Label intro=label("Add someone using their unique Node ID. You can message them when a route becomes available.");
        intro.addCssClass("dim-label");body.append(intro);

        Entry id=field(body,"Node ID","64-character Node ID",peerId,128);
        Entry name=field(body,"Name (optional)","Use their display name","",64);

        Box advanced=new Box(Orientation.VERTICAL,8);
        advanced.setMarginTop(6);
        Label explanation=label("Only needed when you want to specify a direct connection address.");
        explanation.addCssClass("dim-label");advanced.append(explanation);
        Entry host=field(advanced,"Address (optional)","IPv4, IPv6 or hostname","",255);
        Entry port=field(advanced,"TCP port (optional)",Integer.toString(NetworkLimits.DEFAULT_PORT),"",5);
        Revealer reveal=new Revealer();
        reveal.setChild(advanced);reveal.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
        reveal.setTransitionDuration(GtkMotion.PAGE);

        Button options=new Button();options.addCssClass("flat");
        Box optionRow=new Box(Orientation.HORIZONTAL,8);
        Label optionTitle=label("Advanced connection settings");
        optionTitle.setHexpand(true);
        optionRow.append(optionTitle);
        Label arrow=label("›");
        optionRow.append(arrow);options.setChild(optionRow);
        Consumer<Boolean> expand=expanded->{
            boolean open=Boolean.TRUE.equals(expanded);
            reveal.setRevealChild(open);
            arrow.setText(open?"⌄":"›");
            optionTitle.setText(open?"Hide connection settings":"Advanced connection settings");
        };
        options.onClicked(()->expand.accept(!reveal.getRevealChild()));
        body.append(options);body.append(reveal);

        Label error=label("");
        error.addCssClass("error");error.setVisible(false);body.append(error);
        Box actions=new Box(Orientation.HORIZONTAL,8);
        actions.setHalign(Align.END);
        Button cancel=button(actions,"Cancel",panel::close);
        cancel.addCssClass("flat");
        Button add=Button.withLabel("Add contact");add.addCssClass("suggested-action");actions.append(add);

        Runnable submit=()->{
            if(panel.closed||panel.busy)return;
            String node=id.getText().strip().toLowerCase(Locale.ROOT);
            String nickname=name.getText().strip();
            String address=host.getText().strip(),portText=port.getText().strip();
            if(!node.matches("[0-9a-f]{64}")||node.equals(runtime.getNodeId())){
                invalid(error,id,"Enter another node's complete 64-character hexadecimal ID.");return;
            }
            if(nickname.length()>64||nickname.chars().anyMatch(Character::isISOControl)){
                invalid(error,name,"Invalid contact name.");return;
            }
            Integer number=null;
            if(address.isEmpty()&&!portText.isEmpty()){
                expand.accept(true);
                invalid(error,host,"Enter an address when specifying a port.");return;
            }
            if(!address.isEmpty()){
                try {
                    if(address.length()>255||address.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c)))
                        throw new IllegalArgumentException();
                    number=portText.isEmpty()?NetworkLimits.DEFAULT_PORT:Integer.valueOf(portText);
                    if(number<1||number>65535)throw new IllegalArgumentException();
                } catch(IllegalArgumentException failure){
                    expand.accept(true);
                    invalid(error,port,"Enter a valid address and port (1–65535).");return;
                }
            }
            error.setVisible(false);
            Integer connectionPort=number;
            panel.run(()->{
                var service=runtime.getContactService();
                service.addContact(node,nickname.isEmpty()?null:nickname,address.isEmpty()?null:address,connectionPort);
                if(!runtime.getBlockedPeers().contains(node)){
                    try{service.resolveContact(node);}catch(RuntimeException ignored){}
                }
                return service.getEntry(node);
            },entry->{
                panel.onDismiss=()->{};
                panel.close();
                saved.accept(java.util.Objects.requireNonNull(entry));
            });
        };
        add.onClicked(submit::run);
        for(Entry input:java.util.List.of(id,name,host,port)){
            input.onActivate(submit::run);
            input.onChanged(()->error.setVisible(false));
        }
        if(browseAvailable){
            Button discover=new Button();discover.addCssClass("flat");
            Box row=new Box(Orientation.HORIZONTAL,8);
            row.append(SparkIcons.create(SparkIcons.Kind.NETWORK));
            row.append(label("Browse discovered nodes"));
            discover.setChild(row);discover.setHalign(Align.START);
            discover.onClicked(()->{
                if(panel.busy||panel.closed)return;
                panel.onDismiss=()->{};
                panel.close();browse.run();
            });
            body.append(discover);
        }
        body.append(actions);
        panel.window.setDefaultWidget(add);
        panel.window.present();
        GtkMotion.fadeIn(body,GtkMotion.SHORT);
        if(peerId==null||peerId.isBlank())id.grabFocus();else name.grabFocus();
    }

    private static Entry field(Box body,String title,String placeholder,String value,int max){
        Box group=new Box(Orientation.VERTICAL,5);
        Label caption=label(title);caption.addCssClass("heading");group.append(caption);
        Entry input=new Entry();
        input.setPlaceholderText(placeholder);input.setMaxLength(max);
        input.setText(value==null?"":value);input.setWidthChars(10);input.setHexpand(true);
        group.append(input);body.append(group);return input;
    }

    private static void invalid(Label error,Entry input,String message){
        error.setText(message);error.setVisible(true);input.grabFocus();
    }
}
