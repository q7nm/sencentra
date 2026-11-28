package io.github.q7nm.spark;

import io.github.q7nm.spark.app.ContactService;
import io.github.q7nm.spark.peer.PeerInfo;
import io.github.q7nm.spark.storage.DatabaseManager;
import io.github.q7nm.spark.storage.directory.*;
import java.nio.file.*;
import java.util.*;

public final class DirectoryCheck {
    private static String id(int n) { return String.format(Locale.ROOT,"%064x",n); }
    private static void check(boolean value,String message) {
        if(!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("spark-directory-check-");
        try {
            var database=new DatabaseManager(root.resolve("spark.db"));
            database.initialize();
            var peers=new PeerStorage(database);
            var contacts=new ContactStorage(database);
            for(int i=1;i<=240;i++)
                peers.savePeer(new PeerInfo(id(i),new byte[]{1},"Участник "+String.format(Locale.ROOT,"%03d",i),1,1));
            peers.savePeer(new PeerInfo(id(241),new byte[]{1},"100%_literal",1,1));
            contacts.add(id(2),"Alias");
            contacts.add(id(500),"Offline");
            contacts.setAddress(id(500),"::1",5000);
            var service=new ContactService(id(1),contacts,peers,p->p.equals(id(3)),null);
            var found=service.searchDiscovered("УЧАСТНИК",100,0);
            check(found.size()==100 && found.getFirst().nodeId().equals(id(3)) && found.getFirst().directlyConnected(),"Page and Unicode search");
            var second=service.searchDiscovered("участник",100,100);
            var third=service.searchDiscovered("участник",100,200);
            var ids=new HashSet<String>();
            for(var page:List.of(found,second,third))
                for(var entry:page) check(ids.add(entry.nodeId())&&!entry.contact(),"Duplicate or saved peer");
            check(ids.size()==238 && !ids.contains(id(1))&&!ids.contains(id(2)),"Exclusions");
            check(service.searchDiscovered("%_",10,0).getFirst().nodeId().equals(id(241)),"Literal search");
            check(service.getContacts("alias",10,0).getFirst().nodeId().equals(id(2)),"Nickname search");
            var offline=service.getContacts("offline",10,0).getFirst();
            check(!offline.discovered() && offline.manualHost().equals("::1") && offline.manualPort()==5000,"Manual unresolved contact");
            check(service.getContacts("УЧАСТНИК 002",10,0).size()==1,"Contact public name search");
            service.addContact(id(3),null);
            check(service.searchDiscovered("участник 003",10,0).isEmpty(),"Selected contact still visible");
            try {
                service.searchDiscovered("",501,0);
                throw new AssertionError("Invalid page accepted");
            } catch(IllegalArgumentException expected) {}
            System.out.println("SPARK paginated contact selection and Unicode directory checks passed");
        } finally {
            try(var paths=Files.walk(root)) {
                for(Path p:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }
}
