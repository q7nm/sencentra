package io.github.q7nm.spark.gui.widgets;

import io.github.q7nm.spark.app.NodeRuntime;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;

public final class PeerAvatarCache {
    private final int size,capacity;
    public PeerAvatarCache(int size){this(size,128);}
    public PeerAvatarCache(int size,int capacity){this.size=size;this.capacity=capacity;}

    public void retainPeers(Set<String> peers){cache.keySet().retainAll(peers);}
    private record Cached(String label,byte[] source,byte[] png) {}
    private final LinkedHashMap<String,Cached> cache=new LinkedHashMap<>(128,0.75f,true);

    public byte[] peer(NodeRuntime runtime,String peer,String label) {
        var profile=runtime.getCachedPeerProfile(peer).orElse(null);
        return render(peer,label,profile==null?null:profile.avatar());
    }

    public byte[] self(NodeRuntime runtime,String peer,String label) {
        try {
            return render(peer,label,runtime.getProfileService().get().avatar());
        } catch(Exception error) {
            return render(peer,label,null);
        }
    }

    public byte[] render(String peer,String label,byte[] source) {
        Cached previous=cache.get(peer);
        if(previous!=null&&Objects.equals(previous.label(),label)&&Arrays.equals(previous.source(),source))return previous.png();
        String name=label==null||label.equals(peer)?null:label;
        byte[] png;
        try {
            png=AvatarImages.render(source,name,peer,size);
        } catch(IOException|RuntimeException error) {
            return null;
        }
        cache.put(peer,new Cached(label,source,png));
        if(cache.size()>capacity)cache.pollFirstEntry();
        return png;
    }
}
