package io.github.q7nm.spark.gui.settings.widgets;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;
import io.github.q7nm.spark.gui.widgets.FormFields;
import org.gnome.gtk.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.Supplier;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

public final class SettingsForm {
    public static final long MIB=1024L*1024;
    public static final long DAY=86_400_000L;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Runnable changed;
    private Box group;
    public SettingsForm(GtkPanels.Panel panel,NodeRuntime runtime,Runnable changed) {
        this.panel=panel;this.runtime=runtime;this.changed=changed;
    }
    public GtkPanels.Panel panel(){return panel;}
    public NodeRuntime runtime(){return runtime;}
    public Runnable changed(){return changed;}
    public void page(String title) {
        panel.beginSettingsPage(title);
        group=null;
        panel.status.setText("");
        Label header=label(title);
        header.addCssClass("title-1");
        header.setMarginBottom(12);
        panel.body.append(header);
    }
    public void section(String title) {
        Label heading=label(title);
        heading.addCssClass("heading");
        heading.setMarginTop(16);
        panel.body.append(heading);
        group=FormFields.card();
        group.addCssClass("spark-settings-card");
        panel.body.append(group);
    }
    private Box group() {
        if(group==null)section("General");
        return group;
    }
    public void append(Widget widget) {
        FormFields.append(group(),widget);
    }
    private void row(String title,Widget control) {
        Box line=new Box(Orientation.HORIZONTAL,12);
        Label text=label(title);
        text.setHexpand(true);
        text.setValign(Align.CENTER);
        line.append(text);
        control.setValign(Align.CENTER);
        control.setHalign(Align.END);
        line.append(control);
        append(line);
    }
    public Switch toggle(String title,boolean active) {
        Switch control=new Switch();
        control.setActive(active);
        row(title,control);
        return control;
    }
    public CheckButton check(String title,boolean active) {
        CheckButton control=new CheckButton();
        control.setChild(label(title));
        control.setActive(active);
        append(control);
        return control;
    }
    public Entry entry(String title,String value,int max) {
        return FormFields.entry(group(),title,value,null,max);
    }
    public Button button(String title,Runnable action){return actionButton(title,action,false);}

    public Button primary(String title,Runnable action){return actionButton(title,action,true);}

    public Button back(String title,Runnable action){
        return actionButton(title,()->{panel.settingsDirection(false);action.run();},false);
    }

    private Button actionButton(String title,Runnable action,boolean primary){
        Button button=new Button();
        button.addCssClass(primary?"suggested-action":"spark-settings-secondary");
        button.setChild(label(title));
        button.setHalign(Align.START);
        button.onClicked(action::run);
        append(button);
        return button;
    }
    public void info(String text) {
        Label note=label(text);
        note.addCssClass("dim-label");
        append(note);
    }
    public void confirm(String prompt,String accept,Runnable action) {
        if(panel.closed||panel.busy)return;
        io.github.q7nm.spark.gui.widgets.GtkWidgets.confirm(panel.window,prompt,accept,()->{
            if(!panel.closed&&!panel.busy)action.run();
        });
    }
    public void invalid(){panel.status.setText("Invalid value. Check units and limits.");}
    public void saved(String text){changed.run();panel.status.setText(text);}
    public static long quantity(Entry input,long multiplier,long maximum) {
        String text=input.getText().strip();
        if(!text.matches("[0-9]{1,16}(\\.[0-9]{1,24})?"))throw new IllegalArgumentException("Invalid number");
        long value=new BigDecimal(text).multiply(BigDecimal.valueOf(multiplier)).longValueExact();
        if(value<0||value>maximum)throw new IllegalArgumentException("Outside supported range");
        return value;
    }
    public static String units(long bytes,long multiplier) {
        return BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(multiplier)).stripTrailingZeros().toPlainString();
    }
    public static String size(long bytes){return String.format(Locale.ROOT,"%.2f MiB",bytes/(double)MIB);}
    @FunctionalInterface
    public interface IdChange {void set(String id,boolean enabled)throws Exception;}
    public void manageIds(String title,Supplier<Set<String>> source,IdChange change,Runnable back,String add,String remove) {
        page(title);
        section("Manage nodes");
        back("‹ Previous section",back);
        Entry id=entry("Full Node ID","",128);
        primary(add,()->{
            String peer=id.getText().strip().toLowerCase(Locale.ROOT);
            if(!peer.matches("[0-9a-f]{64}")||peer.equals(runtime.getNodeId())){invalid();return;}
            panel.run(()->{change.set(peer,true);return null;},ignored->{changed.run();manageIds(title,source,change,back,add,remove);});
        });
        var ids=source.get().stream().sorted().toList();
        section(ids.size()+" nodes");
        Box list=new Box(Orientation.VERTICAL,4);
        append(list);
        if(ids.isEmpty()){
            Label empty=label("No nodes");empty.addCssClass("dim-label");list.append(empty);
            return;
        }
        // Render in bounded batches on the GTK main loop; the outer settings
        // scroller is the only scroll surface and all entries remain reachable.
        int[] index={0};
        org.gnome.glib.GLib.idleAdd(org.gnome.glib.GLib.PRIORITY_DEFAULT_IDLE,()->{
            if(panel.closed||!panel.currentPage(list))return false;
            int end=Math.min(ids.size(),index[0]+30);
            while(index[0]<end){
                String peer=ids.get(index[0]++);
                Box row=new Box(Orientation.HORIZONTAL,8);
                Label node=copyableLabel(peer);node.addCssClass("monospace");node.setHexpand(true);
                node.setValign(Align.CENTER);row.append(node);
                Button removeButton=new Button();
                removeButton.setChild(io.github.q7nm.spark.gui.widgets.SparkIcons.create(
                        io.github.q7nm.spark.gui.widgets.SparkIcons.Kind.TRASH));
                removeButton.setTooltipText(remove);
                removeButton.addCssClass("flat");removeButton.addCssClass("destructive-action");
                removeButton.setValign(Align.CENTER);
                removeButton.onClicked(()->{
                    if(panel.closed||panel.busy)return;
                    panel.run(()->{change.set(peer,false);return null;},ignored->{
                        changed.run();manageIds(title,source,change,back,add,remove);
                    });
                });
                row.append(removeButton);
                if(list.getFirstChild()!=null)list.append(new Separator(Orientation.HORIZONTAL));
                list.append(row);
            }
            return index[0]<ids.size();
        });
    }
}
