package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.app.profile.ProfileCache;
import io.github.q7nm.spark.gui.widgets.AvatarView;
import io.github.q7nm.spark.gui.widgets.PeerAvatarCache;
import org.gnome.gtk.*;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.label;

final class RemoteProfileView {
    private final String peer,name;
    private final Box root=new Box(Orientation.HORIZONTAL,12);
    private final AvatarView avatar=new AvatarView(72);
    private final PeerAvatarCache images=new PeerAvatarCache(128);
    private final Label status=label(""),description=label(""),unavailable=label("No shared profile available.");
    private ProfileCache.Observation last;

    RemoteProfileView(String peer,String name){
        this.peer=peer;this.name=name;
        avatar.widget().setHalign(Align.START);avatar.widget().setValign(Align.CENTER);
        root.append(avatar.widget());
        Box details=new Box(Orientation.VERTICAL,4);details.setHexpand(true);details.setValign(Align.CENTER);
        Label title=label(name);title.addCssClass("title-2");details.append(title);
        status.addCssClass("dim-label");unavailable.addCssClass("dim-label");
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
