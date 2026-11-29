package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.FormFields;
import io.github.q7nm.spark.gui.widgets.GtkWidgets;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import org.gnome.gtk.*;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.function.Consumer;
import io.github.q7nm.spark.files.image.ImageCompression;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

final class AttachmentDialog {
    record Selection(boolean compressed,String caption){}
    record Preview(String name,long size,byte[] image){}

    private AttachmentDialog(){}

    static Preview prepare(Path path)throws java.io.IOException{
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
            throw new java.io.IOException("Choose a regular file");
        long size=Files.size(path);
        byte[] image=null;
        if(size>0&&size<=ImageCompression.MAX_INPUT_BYTES){
            try(var stream=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){
                byte[] header=stream.readNBytes(8);
                boolean candidate=header.length>=2&&(header[0]&255)==255&&(header[1]&255)==216
                        ||header.length==8&&Arrays.equals(header,new byte[]{(byte)137,80,78,71,13,10,26,10});
                if(candidate){
                    byte[] rest=stream.readNBytes(ImageCompression.MAX_INPUT_BYTES-header.length+1);
                    byte[] input=new byte[header.length+rest.length];
                    try{
                        System.arraycopy(header,0,input,0,header.length);
                        System.arraycopy(rest,0,input,header.length,rest.length);
                        if(input.length<=ImageCompression.MAX_INPUT_BYTES)image=ImageCompression.preview(input);
                    }catch(java.io.IOException unsupported){
                        image=null;
                    }finally{Arrays.fill(input,(byte)0);Arrays.fill(rest,(byte)0);}
                }
            }
        }
        return new Preview(path.getFileName().toString(),size,image);
    }

    static void show(Window parent,Preview preview,String draft,Consumer<Selection> accepted,Runnable cancelled){
        Window dialog=new Window();
        boolean photo=preview.image()!=null;
        dialog.setTitle(photo?"Send an image":"Send a file");
        dialog.setTransientFor(parent);dialog.setModal(true);dialog.setDestroyWithParent(true);
        dialog.setResizable(false);dialog.setDefaultSize(420,-1);
        FormFields.install(dialog);
        Box body=new Box(Orientation.VERTICAL,12);
        body.addCssClass("spark-dialog");
        body.setMarginStart(20);body.setMarginEnd(20);body.setMarginTop(20);body.setMarginBottom(20);
        Label title=label(photo?"Send an image":"Send a file");title.addCssClass("title-2");
        body.append(title);
        Stack views=new Stack();
        views.setVhomogeneous(false);
        views.setInterpolateSize(true);
        views.setVexpand(false);
        views.setTransitionDuration(GtkMotion.SHORT);views.setTransitionType(StackTransitionType.CROSSFADE);
        Box file=new Box(Orientation.HORIZONTAL,10);file.addCssClass("spark-attachment-summary");
        file.setValign(Align.CENTER);
        var fileIcon=SparkIcons.create(SparkIcons.Kind.DOCUMENT,28);
        fileIcon.setValign(Align.CENTER);file.append(fileIcon);
        Box details=new Box(Orientation.VERTICAL,3);details.setHexpand(true);details.setValign(Align.CENTER);
        Label filename=label(preview.name());filename.addCssClass("heading");details.append(filename);
        Label size=label(AttachmentWidgets.bytes(preview.size()));size.addCssClass("dim-label");details.append(size);
        file.append(details);views.addNamed(file,"file");
        if(photo){
            Picture picture=new Picture();picture.setCanShrink(true);
            try{
                var texture=org.gnome.gdk.Texture.fromBytes(preview.image());
                double scale=Math.min(340.0/texture.getWidth(),300.0/texture.getHeight());
                picture.setSizeRequest(Math.max(1,(int)Math.round(texture.getWidth()*scale)),
                        Math.max(1,(int)Math.round(texture.getHeight()*scale)));
                picture.setPaintable(texture);
            }catch(org.javagi.base.GErrorException invalid){
                throw new IllegalStateException("Could not decode attachment preview",invalid);
            }finally{Arrays.fill(preview.image(),(byte)0);}
            picture.setHalign(Align.CENTER);picture.setValign(Align.CENTER);
            views.addNamed(picture,"photo");
        }
        views.setVisibleChildName(photo?"photo":"file");
        body.append(views);
        CheckButton asFile=check(body,"Send as file",!photo);
        asFile.setVisible(photo);
        asFile.onToggled(()->{
            boolean original=asFile.getActive();
            views.setVisibleChildName(original?"file":"photo");
            UiUpdatesTitle(title,original?"Send a file":"Send an image");
            dialog.setTitle(original?"Send a file":"Send an image");
            dialog.setDefaultSize(420,-1);
        });
        body.append(label("Caption"));
        TextView caption=new TextView();caption.setWrapMode(WrapMode.WORD_CHAR);
        caption.getBuffer().setText(draft,-1);
        caption.setLeftMargin(8);caption.setRightMargin(8);caption.setTopMargin(6);caption.setBottomMargin(6);
        caption.addCssClass("spark-composer-text");
        body.append(ChatComposer.boundedInput(caption,48,120));
        Box buttons=new Box(Orientation.HORIZONTAL,8);buttons.setHalign(Align.END);
        boolean[] confirmed={false},finished={false};
        Button cancel=button(buttons,"Cancel",dialog::close);
        cancel.addCssClass("flat");
        Runnable submit=()->{
            if(finished[0])return;
            Selection result=new Selection(photo&&!asFile.getActive(),text(caption));
            confirmed[0]=true;dialog.close();accepted.accept(result);
        };
        Button send=button(buttons,"Send",submit);
        send.addCssClass("suggested-action");
        EventControllerKey keys=new EventControllerKey();
        keys.setPropagationPhase(PropagationPhase.CAPTURE);
        keys.onKeyPressed((key,code,modifiers)->{
            if((key!=0xff0d&&key!=0xff8d)
                    ||modifiers.contains(org.gnome.gdk.ModifierType.SHIFT_MASK)
                    ||modifiers.contains(org.gnome.gdk.ModifierType.CONTROL_MASK)
                    ||modifiers.contains(org.gnome.gdk.ModifierType.ALT_MASK))return false;
            submit.run();return true;
        });
        caption.addController(keys);
        body.append(buttons);dialog.setChild(body);dialog.setDefaultWidget(send);
        GtkWidgets.closeOnEscape(dialog);
        dialog.onCloseRequest(()->{
            if(!finished[0]){
                finished[0]=true;
                if(!confirmed[0])cancelled.run();
            }
            return false;
        });
        dialog.present();GtkMotion.fadeIn(body,GtkMotion.SHORT);caption.grabFocus();
    }

    private static void UiUpdatesTitle(Label label,String value){
        io.github.q7nm.spark.gui.widgets.UiUpdates.text(label,value);
    }
}
