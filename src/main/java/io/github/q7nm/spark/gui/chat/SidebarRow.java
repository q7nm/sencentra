package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.chat.ChatSidebar.Row;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import org.gnome.gdk.Texture;
import org.gnome.gtk.*;
import org.gnome.pango.EllipsizeMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.function.Consumer;

final class SidebarRow {
    final Button button=new Button();
    final Picture avatar=new Picture();
    final Label title=new Label(""),detail=new Label(""),timestamp=new Label(""),unread=new Label("");
    final Image pin=SparkIcons.create(SparkIcons.Kind.PIN);
    final Image plus=SparkIcons.create(SparkIcons.Kind.PLUS);
    private final Revealer unreadReveal=new Revealer();
    private Row row;
    private Consumer<Row> action;
    private byte[] currentAvatar;
    SidebarRow(){
        button.addCssClass("spark-sidebar-row");button.setHexpand(true);
        Box content=new Box(Orientation.HORIZONTAL,10);
        avatar.setSizeRequest(44,44);avatar.setValign(Align.CENTER);avatar.setHalign(Align.CENTER);
        content.append(avatar);
        Box labels=new Box(Orientation.VERTICAL,5);labels.setHexpand(true);
        Box upper=new Box(Orientation.HORIZONTAL,6);
        compact(title);title.setHexpand(true);title.addCssClass("heading");upper.append(title);
        timestamp.addCssClass("dim-label");timestamp.addCssClass("caption");upper.append(timestamp);
        labels.append(upper);
        Box lower=new Box(Orientation.HORIZONTAL,5);
        compact(detail);detail.setHexpand(true);detail.addCssClass("dim-label");lower.append(detail);
        pin.setVisible(false);lower.append(pin);
        unread.addCssClass("spark-unread");
        unreadReveal.setChild(unread);unreadReveal.setTransitionType(RevealerTransitionType.SLIDE_LEFT);
        unreadReveal.setTransitionDuration(GtkMotion.SHORT);lower.append(unreadReveal);
        plus.setVisible(false);lower.append(plus);
        labels.append(lower);content.append(labels);button.setChild(content);
        button.onClicked(()->{if(row!=null&&action!=null)action.accept(row);});
    }
    void update(Row value,Consumer<Row> handler,String mode){
        row=value;action=handler;
        title.setText(value.label());
        detail.setText(value.detail());
        timestamp.setText(time(value.timestamp()));timestamp.setVisible(value.timestamp()>0);
        pin.setVisible(value.pinned());
        if(value.unread()>0)unread.setText(value.unread()>999?"999+":Long.toString(value.unread()));
        unreadReveal.setRevealChild(value.unread()>0);
        plus.setVisible("DISCOVERED".equals(mode));
        if(value.connected())detail.addCssClass("spark-connected");else detail.removeCssClass("spark-connected");
        button.setTooltipText(value.label()+"\n"+value.peerId());
        if(currentAvatar!=value.avatar()){currentAvatar=value.avatar();picture(avatar,currentAvatar);}
    }

    private static final DateTimeFormatter CLOCK=DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DAY=DateTimeFormatter.ofPattern("MMM d");
    private static final DateTimeFormatter YEAR=DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static void compact(Label label){
        label.setHalign(Align.START);label.setEllipsize(EllipsizeMode.END);
        label.setWidthChars(1);
    }

    private static void picture(Picture picture,byte[] png){
        try{picture.setPaintable(png==null?null:Texture.fromBytes(png));}
        catch(Exception error){picture.setPaintable(null);}
    }

    private static String time(long millis){
        if(millis<=0)return "";
        var date=Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault());
        LocalDate today=LocalDate.now();
        return date.toLocalDate().equals(today)?CLOCK.format(date):
                date.getYear()==today.getYear()?DAY.format(date):YEAR.format(date);
    }
}
