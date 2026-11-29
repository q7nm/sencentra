package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.*;
import org.gnome.gtk.*;
import org.gnome.pango.EllipsizeMode;

final class ChatHeader {
    private final Box root=new Box(Orientation.HORIZONTAL,8);
    final Button profile=new Button(),search=new Button();
    final Label title=new Label(""),status=new Label(""),typing=new Label("");
    private final AvatarView avatar=new AvatarView(44);
    private final byte[] placeholder=placeholder();

    ChatHeader(){
        root.addCssClass("spark-chat-header");
        Box identity=new Box(Orientation.HORIZONTAL,10);
        identity.append(avatar.widget());
        Box labels=new Box(Orientation.VERTICAL,3);
        labels.setHexpand(true);labels.setValign(Align.CENTER);
        for(Label label:new Label[]{title,status,typing}){
            label.setHalign(Align.START);label.setWidthChars(1);
            label.setEllipsize(EllipsizeMode.END);
        }
        title.addCssClass("heading");status.addCssClass("dim-label");
        status.addCssClass("caption");typing.addCssClass("accent");typing.addCssClass("caption");
        status.setVisible(false);typing.setVisible(false);
        labels.append(title);labels.append(status);labels.append(typing);identity.append(labels);
        profile.setChild(identity);profile.setHexpand(true);profile.addCssClass("spark-chat-action");
        profile.setTooltipText("Contact and conversation");
        search.setChild(SparkIcons.create(SparkIcons.Kind.SEARCH));
        search.addCssClass("spark-chat-action");search.setTooltipText("Search chat");
        search.setValign(Align.CENTER);
        root.append(profile);root.append(search);root.setVisible(false);
    }

    private static byte[] placeholder(){
        try{return AvatarImages.render(null,null,null,88);}
        catch(Exception failure){return null;}
    }

    Box widget(){return root;}

    void select(String name,byte[] image){
        UiUpdates.text(title,name);avatar.setImage(image==null?placeholder:image);
        UiUpdates.visible(root,true);
    }

    void update(String name,byte[] image,String detail){
        UiUpdates.text(title,name);
        if(image!=null)avatar.setImage(image);
        UiUpdates.text(status,detail==null?"":detail);
        UiUpdates.visible(status,detail!=null&&!detail.isBlank()&&!typing.getVisible());
    }
}
