package io.github.q7nm.spark;

import io.github.q7nm.spark.backup.*;
import io.github.q7nm.spark.config.ProfileLock;
import io.github.q7nm.spark.files.model.FileAttachmentMetadata;
import io.github.q7nm.spark.files.storage.FileSpool;
import io.github.q7nm.spark.identity.*;
import io.github.q7nm.spark.security.offline.OfflineEncryptionService;
import io.github.q7nm.spark.security.vault.*;
import io.github.q7nm.spark.storage.DatabaseManager;
import java.nio.file.*;
import java.sql.*;
import java.security.GeneralSecurityException;
import java.util.*;

public final class BackupRestoreCheck {
    private interface Checked { void run() throws Exception; }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void rejected(Checked action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Invalid restore accepted");
        } catch (java.io.IOException | SQLException | GeneralSecurityException expected) {}
    }

    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("spark-restore-check-");
        char[] password="backup-password".toCharArray(), newPassword="recovered-password".toCharArray();
        byte[] recovery=BackupArchive.generateRecoveryKey();
        try (var vault=new VaultManager(root.resolve("source/keys/vault.bin"))) {
            vault.create(password);
            Path identityPath=root.resolve("source/keys/identity.bin");
            var identity=new IdentityManager(new IdentityStorage(vault,identityPath)).createIdentity();
            String local=identity.nodeId(),peer="a".repeat(64),messageId=UUID.randomUUID().toString();
            byte[] offline=new OfflineEncryptionService(identity,vault).publicBundle().encryptionKey();
            byte[] text="authenticated history".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] file=new byte[500000];
            new Random(7).nextBytes(file);
            Path sourceFile=Files.write(root.resolve("original.bin"),file);
            var source=new DatabaseManager(root.resolve("source/spark.db"));
            source.initialize();
            String transferId;
            try (var spool=FileSpool.open(source,local,vault);
                 var history=new HistoryEncryptionService(vault.deriveKey("history"));
                 var c=source.getConnection()) {
                var manifest=spool.prepareOutgoing(sourceFile,peer,"application/octet-stream");
                transferId=manifest.transferId();
                try (var p=c.prepareStatement("""
                        INSERT INTO messages(message_id,source_id,destination_id,encrypted_payload,local_payload,
                            created_at,status,control,file_offer_record,attachment_metadata)
                        VALUES (?,?,?,X'',?,1,'DELIVERED',0,0,NULL),(?,?,?,X'',NULL,2,'DELIVERED',1,1,?)
                        """)) {
                    p.setString(1,messageId);p.setString(2,local);p.setString(3,peer);
                    p.setBytes(4,history.encrypt(text,messageId,local,peer));
                    p.setString(5,transferId);p.setString(6,local);p.setString(7,peer);
                    p.setBytes(8,history.encrypt(new FileAttachmentMetadata(manifest,"",null).encode(),transferId,local,peer));
                    p.executeUpdate();
                }
                try (var p=c.prepareStatement("""
                        INSERT INTO file_offers(transfer_id,source_id,destination_id,state,created_at,delivered,next_chunk)
                        VALUES (?,?,?,'ACCEPTED',2,1,?)
                        """)) {
                    p.setString(1,transferId);p.setString(2,local);p.setString(3,peer);
                    p.setInt(4,manifest.chunkCount());p.executeUpdate();
                }
            }
            Path archive=root.resolve("copy.sparkbackup");
            BackupSnapshot.create(source,identityPath,vault,new BackupSelection(true,true,true,true,true,true),
                    root,archive,recovery);
            Path profile=root.resolve("target");
            Files.createDirectory(profile);
            Path sentinel=Files.writeString(profile.resolve("existing"),"old profile");
            rejected(()->BackupRestore.restore(archive,profile,password,false));
            try (var locked=ProfileLock.acquire(profile)) {
                rejected(()->BackupRestore.restore(archive,profile,password,true));
                rejected(()->{try(var ignored=ProfileLock.acquire(profile)) {}});
            }
            rejected(()->BackupRestore.restore(archive,profile,newPassword,true));
            check(Files.readString(sentinel).equals("old profile"),"Existing profile changed on error");
            byte[] damaged=Files.readAllBytes(archive);
            damaged[damaged.length-1]^=1;
            Path invalid=Files.write(root.resolve("invalid.sparkbackup"),damaged);
            rejected(()->BackupRestore.restore(invalid,profile,password,true));
            check(Files.exists(sentinel),"Existing profile lost on tamper");
            Path malformed=Files.write(root.resolve("malformed"),new byte[20]);
            Path malformedArchive=root.resolve("malformed.sparkbackup");
            BackupArchive.write(malformed,malformedArchive,vault,null);
            rejected(()->BackupRestore.restore(malformedArchive,profile,password,true));
            check(Files.exists(sentinel),"Existing profile lost on invalid snapshot");
            var restored=BackupRestore.restore(archive,profile,password,true);
            check(restored.nodeId().equals(local),"Restored node ID mismatch");
            check(Files.readString(restored.previousProfile().resolve("existing")).equals("old profile"),"Previous profile missing");
            verify(profile,password,local,peer,messageId,text,transferId,file,offline);
            rejected(()->BackupRestore.restore(archive,profile,password,true));
            Path recovered=root.resolve("recovered");
            var result=BackupRestore.restoreWithRecovery(archive,recovered,recovery,newPassword,false);
            check(result.previousProfile()==null && result.nodeId().equals(local),"Recovery result mismatch");
            verify(recovered,newPassword,local,peer,messageId,text,transferId,file,offline);
            Path interrupted=root.resolve("interrupted");
            try(var guard=ProfileLock.acquire(interrupted)) {
                Files.createDirectory(guard.previousProfile());
                Files.writeString(guard.previousProfile().resolve("marker"),"retained");
                guard.recoverInterruptedReplacement();
                check(Files.exists(interrupted.resolve("marker")),"Interrupted replacement not recovered");
            }
            try (var paths=Files.list(root)) {
                check(paths.noneMatch(p->p.getFileName().toString().startsWith(".spark-restore-")),"Restore staging leaked");
            }
            System.out.println("SPARK verified offline profile restore, file continuity and replacement checks passed");
        } finally {
            Arrays.fill(password,'\0');Arrays.fill(newPassword,'\0');Arrays.fill(recovery,(byte)0);
            try(var paths=Files.walk(root)) {
                for(Path p:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    private static void verify(Path profile,char[] password,String local,String peer,String messageId,byte[] text,
                               String transferId,byte[] file,byte[] offline) throws Exception {
        try(var vault=new VaultManager(profile.resolve("keys/vault.bin"))) {
            vault.unlock(password);
            var identity=new IdentityStorage(vault,profile.resolve("keys/identity.bin")).load();
            check(identity.nodeId().equals(local),"Identity changed");
            check(Arrays.equals(offline,new OfflineEncryptionService(identity,vault).publicBundle().encryptionKey()),"Offline key changed");
            var database=new DatabaseManager(profile.resolve("spark.db"));
            try(var history=new HistoryEncryptionService(vault.deriveKey("history"));
                var c=database.getConnection();
                var p=c.prepareStatement("SELECT local_payload FROM messages WHERE message_id=?")) {
                p.setString(1,messageId);
                try(var rows=p.executeQuery()) {
                    check(rows.next() && Arrays.equals(text,history.decrypt(rows.getBytes(1),messageId,local,peer)),"History changed");
                }
            }
            try(var spool=FileSpool.open(database,local,vault)) {
                Path output=profile.resolve("exported.bin");
                spool.export(transferId,output);
                check(Arrays.equals(file,Files.readAllBytes(output)),"Restored file changed");
            }
        }
    }
}
