package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.FormFields;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import io.github.q7nm.spark.peer.DirectoryEntry;
import org.gnome.gtk.*;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

final class AddContactDialog {
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Consumer<DirectoryEntry> saved;
    private final ExecutorService worker;

    AddContactDialog(GtkPanels.Panel panel,NodeRuntime runtime,ExecutorService worker,Consumer<DirectoryEntry> saved){
        this.panel=panel;this.runtime=runtime;this.saved=saved;this.worker=worker;
    }

    void show(){
        FormFields.install(panel.window);
        Stack pages=new Stack();
        pages.setVhomogeneous(true);
        pages.setHhomogeneous(true);
        pages.setVexpand(true);
        panel.body.setVexpand(true);
        panel.window.setDefaultSize(440,500);
        panel.body.setMarginTop(14);panel.body.setMarginBottom(12);
        panel.body.setMarginStart(16);panel.body.setMarginEnd(16);
        pages.setTransitionDuration(GtkMotion.PAGE);
        Box body=new Box(Orientation.VERTICAL,8);
        body.setMarginEnd(8);
        body.setMarginBottom(4);

        Box identity=FormFields.card();
        Entry id=FormFields.entry(identity,"Node ID","","64-character Node ID",128);
        Entry name=FormFields.entry(identity,"Name (optional)","","Use their display name",64);
        var preview=new ContactPreview(panel,runtime,worker,id,name);
        body.append(preview.widget());
        body.append(identity);

        Box advanced=new Box(Orientation.VERTICAL,4);
        Box connection=FormFields.card();
        connection.setMarginTop(8);
        Box addressRow=new Box(Orientation.HORIZONTAL,10);
        Box addressField=new Box(Orientation.VERTICAL,4);
        addressField.setHexpand(true);
        Label addressLabel=label("Address (optional)");addressLabel.addCssClass("dim-label");
        Entry host=FormFields.input("","IPv4, IPv6 or hostname",255);
        addressField.append(addressLabel);addressField.append(host);
        Box portField=new Box(Orientation.VERTICAL,4);
        Label portLabel=label("TCP port");portLabel.addCssClass("dim-label");
        Entry port=FormFields.input("",Integer.toString(NetworkLimits.DEFAULT_PORT),5);
        port.setWidthChars(5);port.setMaxWidthChars(5);port.setHexpand(false);
        portField.append(portLabel);portField.append(port);
        addressRow.append(addressField);addressRow.append(portField);
        FormFields.append(connection,addressRow);
        advanced.append(connection);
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
        Box extra=new Box(Orientation.VERTICAL,0);
        extra.append(options);extra.append(reveal);
        body.append(extra);

        Label error=label("");
        error.addCssClass("error");error.setVisible(false);body.append(error);
        Box actions=new Box(Orientation.HORIZONTAL,8);
        actions.setHalign(Align.END);
        Button cancel=button(actions,"Cancel",panel::close);
        cancel.addCssClass("flat");
        Button add=Button.withLabel("Add contact");add.addCssClass("suggested-action");actions.append(add);

        Runnable submit=()->{
            if(panel.closed||panel.busy||!"form".equals(pages.getVisibleChildName()))return;
            String node=id.getText().strip().toLowerCase(Locale.ROOT);
            String nickname=preview.nickname();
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
            Runnable save=()->panel.run(()->{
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
            if(preview.isKnown(node))save.run();
            else confirm(panel.window,"This Node ID has not been discovered yet. It may be offline or incorrect. Add it anyway?","Add contact",save);
        };
        add.onClicked(submit::run);
        for(Entry input:java.util.List.of(id,name,host,port)){
            input.onActivate(submit::run);
            input.onChanged(()->error.setVisible(false));
        }
        Button discover=new Button();discover.addCssClass("flat");
        Box row=new Box(Orientation.HORIZONTAL,8);
        row.append(SparkIcons.create(SparkIcons.Kind.NETWORK));
        Label browseTitle=label("Browse discovered nodes");browseTitle.setHexpand(true);
        row.append(browseTitle);row.append(SparkIcons.create(SparkIcons.Kind.RIGHT));
        discover.setChild(row);discover.setHalign(Align.FILL);
        body.append(discover);

        Runnable back=()->{
            pages.setVisibleChildFull("form",StackTransitionType.SLIDE_RIGHT);
            panel.window.setDefaultWidget(add);
            discover.grabFocus();
        };
        var nodes=new DiscoveredNodesPage(panel,runtime,worker,back,entry->{
            String prior=id.getText().strip();
            if(!prior.equalsIgnoreCase(entry.nodeId())){
                host.setText("");port.setText("");
            }
            id.setText(entry.nodeId());
            back.run();
            name.grabFocus();
        });
        ScrolledWindow formScroll=new ScrolledWindow();
        formScroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        formScroll.setPropagateNaturalHeight(false);
        formScroll.setPropagateNaturalWidth(false);
        formScroll.setOverlayScrolling(false);
        formScroll.addCssClass("spark-contact-scroll");
        formScroll.setVexpand(true);
        formScroll.setChild(body);
        Box formPage=new Box(Orientation.VERTICAL,8);
        formPage.setVexpand(true);
        formPage.append(formScroll);
        formPage.append(actions);
        pages.addNamed(formPage,"form");
        pages.addNamed(nodes.widget(),"nodes");
        pages.setVisibleChildName("form");
        panel.body.append(pages);
        discover.onClicked(()->{
            if(panel.closed||panel.busy)return;
            panel.window.setDefaultWidget(null);
            pages.setVisibleChildFull("nodes",StackTransitionType.SLIDE_LEFT);
            nodes.enter();
        });
        panel.window.setDefaultWidget(add);
        panel.window.present();
        GtkMotion.fadeIn(panel.body,GtkMotion.SHORT);
        id.grabFocus();
    }

    private static void invalid(Label error,Entry input,String message){
        error.setText(message);error.setVisible(true);input.grabFocus();
    }
}
