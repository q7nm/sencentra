package io.github.q7nm.spark.gui.dialogs;

import io.github.q7nm.spark.app.profile.ProfileCache;
import io.github.q7nm.spark.gui.widgets.AvatarView;
import io.github.q7nm.spark.gui.widgets.PeerAvatarCache;
import org.gnome.gtk.Box;
import org.gnome.gtk.Label;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.label;

final class RemoteProfileView {
    private final String peer,name;
    private final Box root;
    private final AvatarView avatar;
    private final PeerAvatarCache images=new PeerAvatarCache(128);
    private final Label status=label(""),description=label(""),unavailable=label("No shared profile available.");
    private ProfileCache.Observation last;

    RemoteProfileView(String peer,String name){
        this.peer=peer;this.name=name;
        avatar=new AvatarView(72);
        status.addCssClass("dim-label");unavailable.addCssClass("dim-label");
        root=ProfileIdentityView.header(avatar,name,status,description,unavailable);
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
