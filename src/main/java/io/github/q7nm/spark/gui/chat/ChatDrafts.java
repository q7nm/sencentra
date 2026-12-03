package io.github.q7nm.spark.gui.chat;

import java.util.LinkedHashMap;
import java.util.Map;

final class ChatDrafts {
    private static final int LIMIT=64;
    record Draft(String text,String reply,String edit,String original,String description){}
    private final Map<String,Draft> drafts=new LinkedHashMap<>();

    boolean save(String peer,Draft draft){
        if(draft.text().isEmpty()&&draft.reply()==null&&draft.edit()==null){
            drafts.remove(peer);
            return true;
        }
        if(!drafts.containsKey(peer)&&drafts.size()>=LIMIT)return false;
        drafts.put(peer,draft);
        return true;
    }

    Draft take(String peer){return drafts.remove(peer);}
}
