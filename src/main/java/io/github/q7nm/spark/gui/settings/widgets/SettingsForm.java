package io.github.q7nm.spark.gui.settings.widgets;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;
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
        clear(panel.body);
        group=null;
        panel.status.setText("");
        Label header=label(title);
        header.addCssClass("title-1");
        header.setMarginBottom(12);
        panel.body.append(header);
        io.github.q7nm.spark.gui.widgets.GtkMotion.fadeIn(panel.body,180);
    }
    public void section(String title) {
        Label heading=label(title);
        heading.addCssClass("heading");
        heading.setMarginTop(16);
        panel.body.append(heading);
        group=new Box(Orientation.VERTICAL,0);
        group.addCssClass("spark-settings-card");
        group.setHexpand(true);
        group.setHalign(Align.FILL);
        panel.body.append(group);
    }
    private Box group() {
        if(group==null)section("General");
        return group;
    }
    public void append(Widget widget) {
        Box box=group();
        Separator separator=new Separator(Orientation.HORIZONTAL);
        boolean hasPrevious=box.getFirstChild()!=null;
        if(hasPrevious)box.append(separator);
        Box row=new Box(Orientation.VERTICAL,4);
        row.setMarginStart(16);row.setMarginEnd(16);row.setMarginTop(12);row.setMarginBottom(12);
        row.append(widget);
        box.append(row);
        Runnable visibility=()->{
            row.setVisible(widget.getVisible());
            if(hasPrevious)separator.setVisible(widget.getVisible());
        };
        widget.onNotify("visible",ignored->visibility.run());
        visibility.run();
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
        Entry field=new Entry();
        field.setMaxLength(max);
        field.setText(value==null?"":value);
        field.setWidthChars(10);
        field.setMaxWidthChars(18);
        field.setHexpand(true);
        field.setHalign(Align.FILL);
        Box contents=new Box(Orientation.VERTICAL,5);
        Label caption=label(title);
        caption.addCssClass("dim-label");
        contents.append(caption);
        contents.append(field);
        append(contents);
        return field;
    }
    public Button button(String title,Runnable action) {
        Button button=new Button();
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
        button("‹ Previous section",back);
        Entry id=entry("Full Node ID","",128);
        button(add,()->{
            String peer=id.getText().strip().toLowerCase(Locale.ROOT);
            if(!peer.matches("[0-9a-f]{64}")||peer.equals(runtime.getNodeId())){invalid();return;}
            panel.run(()->{change.set(peer,true);return null;},ignored->{changed.run();manageIds(title,source,change,back,add,remove);});
        });
        var ids=source.get().stream().sorted().toList();
        section(ids.size()+" nodes");
        Box list=new Box(Orientation.VERTICAL,6);
        append(list);
        int[] offset={0};
        Button previous=Button.withLabel("Previous"),next=Button.withLabel("Next");
        Runnable render=()->{
            clear(list);
            int end=Math.min(ids.size(),offset[0]+30);
            for(String peer:ids.subList(offset[0],end)){
                list.append(copyableLabel(peer));
                io.github.q7nm.spark.gui.widgets.GtkWidgets.button(list,remove,()->panel.run(()->{change.set(peer,false);return null;},
                        ignored->{changed.run();manageIds(title,source,change,back,add,remove);}));
            }
            previous.setSensitive(offset[0]>0);next.setSensitive(end<ids.size());
        };
        Box pages=new Box(Orientation.HORIZONTAL,6);
        pages.append(previous);pages.append(next);append(pages);
        previous.onClicked(()->{offset[0]=Math.max(0,offset[0]-30);render.run();});
        next.onClicked(()->{offset[0]+=30;render.run();});
        render.run();
    }
}
