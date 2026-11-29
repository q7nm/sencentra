package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.widgets.AvatarImages;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;

final class SidebarAvatars {
    private record Cached(String label,byte[] source,byte[] png) {}
    private final LinkedHashMap<String,Cached> cache=new LinkedHashMap<>(128,0.75f,true);

    byte[] peer(NodeRuntime runtime,String peer,String label) {
        var profile=runtime.getCachedPeerProfile(peer).orElse(null);
        return render(peer,label,profile==null?null:profile.avatar());
    }

    byte[] self(NodeRuntime runtime,String peer,String label) {
        try {
            return render(peer,label,runtime.getProfileService().get().avatar());
        } catch(Exception error) {
            return render(peer,label,null);
        }
    }

    private byte[] render(String peer,String label,byte[] source) {
        Cached previous=cache.get(peer);
        if(previous!=null&&Objects.equals(previous.label(),label)&&Arrays.equals(previous.source(),source))return previous.png();
        String name=label==null||label.equals(peer)?null:label;
        byte[] png;
        try {
            png=AvatarImages.render(source,name,peer,44);
        } catch(IOException|RuntimeException error) {
            return null;
        }
        cache.put(peer,new Cached(label,source,png));
        if(cache.size()>128)cache.pollFirstEntry();
        return png;
    }
}
