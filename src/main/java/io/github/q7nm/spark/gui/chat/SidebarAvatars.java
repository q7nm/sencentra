package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.widgets.PeerAvatarCache;

final class SidebarAvatars {
    private final PeerAvatarCache cache=new PeerAvatarCache(88);
    byte[] peer(NodeRuntime runtime,String peer,String label){return cache.peer(runtime,peer,label);}
    byte[] self(NodeRuntime runtime,String peer,String label){return cache.self(runtime,peer,label);}
}
