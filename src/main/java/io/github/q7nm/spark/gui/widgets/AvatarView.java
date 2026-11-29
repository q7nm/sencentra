package io.github.q7nm.spark.gui.widgets;

import org.gnome.gdk.Texture;
import org.gnome.gtk.*;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

public final class AvatarView {
    private static final Map<Integer,byte[]> DEFAULTS=new HashMap<>();
    private final Overlay root=new Overlay();
    private final Stack images=new Stack();
    private final Picture[] pictures={new Picture(),new Picture()};
    private byte[] shown,queued;
    private int index;

    public AvatarView(int size){
        Box bounds=new Box(Orientation.VERTICAL,0);
        bounds.setSizeRequest(size,size);
        root.setChild(bounds);
        root.setHalign(Align.CENTER);
        root.setValign(Align.CENTER);
        images.setTransitionDuration(GtkMotion.PAGE);
        for(int i=0;i<pictures.length;i++){
            Picture picture=pictures[i];
            picture.setCanShrink(true);
            picture.setHalign(Align.FILL);
            picture.setValign(Align.FILL);
            images.addNamed(picture,Integer.toString(i));
        }
        images.setVisibleChildName("0");
        root.addOverlay(images);
        root.setMeasureOverlay(images,false);
        images.onNotify("transition-running",ignored->{
            if(!images.getTransitionRunning())finishTransition();
        });
        byte[] fallback=DEFAULTS.computeIfAbsent(size,AvatarView::defaultImage);
        setImage(fallback);
    }

    public Widget widget(){return root;}

    private static byte[] defaultImage(int size){
        try{return AvatarImages.render(null,null,null,Math.min(128,Math.max(16,size*2)));}
        catch(Exception error){return null;}
    }

    public void setImage(byte[] png){
        if(png==null)return;
        if(images.getTransitionRunning()){
            queued=Arrays.equals(shown,png)?null:png;
            return;
        }
        if(Arrays.equals(shown,png))return;
        try{
            Texture texture=Texture.fromBytes(png);
            boolean animate=shown!=null&&root.getMapped();
            shown=png;
            if(!animate){
                pictures[index].setPaintable(texture);
            }else{
                index=1-index;
                pictures[index].setPaintable(texture);
                images.setVisibleChildFull(Integer.toString(index),StackTransitionType.CROSSFADE);
            }
            if(!images.getTransitionRunning())finishTransition();
        }catch(Exception ignored){}
    }

    private void finishTransition(){
        pictures[1-index].setPaintable(null);
        byte[] next=queued;
        queued=null;
        if(next!=null)setImage(next);
    }
}
