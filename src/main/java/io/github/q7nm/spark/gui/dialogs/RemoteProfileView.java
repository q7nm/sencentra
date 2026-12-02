package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.app.profile.ProfileCache;
import io.github.q7nm.spark.gui.widgets.AvatarView;
import io.github.q7nm.spark.gui.widgets.PeerAvatarCache;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.label;

final class RemoteProfileView {
    private final String peer,name;
    private final Box root;
    private final AvatarView avatar;
    private final PeerAvatarCache images=new PeerAvatarCache(128);
    private final Label status=label(""),description=label(""),unavailable=label("No shared profile available.");
    private ProfileCache.Observation last;

    RemoteProfileView(String peer,String name){this(peer,name,false);}

    RemoteProfileView(String peer,String name,boolean centered){
        this.peer=peer;this.name=name;
        root=new Box(centered?Orientation.VERTICAL:Orientation.HORIZONTAL,12);
        avatar=new AvatarView(centered?96:72);
        avatar.widget().setHalign(centered?Align.CENTER:Align.START);avatar.widget().setValign(Align.CENTER);
        root.append(avatar.widget());
        Box details=new Box(Orientation.VERTICAL,4);details.setHexpand(true);details.setValign(Align.CENTER);
        Label title=label(name);title.addCssClass("title-2");details.append(title);
        status.addCssClass("dim-label");unavailable.addCssClass("dim-label");
        if(centered){
            title.setHalign(Align.CENTER);status.setHalign(Align.CENTER);
            unavailable.setHalign(Align.CENTER);
        }
        details.append(status);details.append(description);details.append(unavailable);root.append(details);
        status.setVisible(false);description.setVisible(false);
    }

    Box widget(){return root;}

    void update(ProfileCache.Observation observation){
        if(observation.equals(last))return;
        last=observation;
        avatar.setImage(images.peer(peer,name,observation));
        var details=observation.details().orElse(null);
        if(details==null&&!observation.withdrawn())return;
        unavailable.setVisible(details==null);
        show(status,details==null?null:details.status());
        show(description,details==null?null:details.description());
    }

    private static void show(Label label,String value){
        label.setText(value==null?"":value);
        label.setVisible(value!=null&&!value.isBlank());
    }
}
