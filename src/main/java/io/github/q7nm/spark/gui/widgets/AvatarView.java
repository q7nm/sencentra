package io.github.q7nm.spark.gui.widgets;

import org.gnome.gtk.*;

public final class AvatarView {
    private final Overlay root=new Overlay();
    private final Picture picture=new Picture();

    public AvatarView(int size){
        Box bounds=new Box(Orientation.VERTICAL,0);
        bounds.setSizeRequest(size,size);
        root.setChild(bounds);
        root.setHalign(Align.CENTER);
        root.setValign(Align.CENTER);
        picture.setCanShrink(true);
        picture.setHalign(Align.FILL);
        picture.setValign(Align.FILL);
        root.addOverlay(picture);
        root.setMeasureOverlay(picture,false);
    }

    public Widget widget(){return root;}

    public void setImage(byte[] png){GtkWidgets.image(picture,png);}
}
