package io.github.q7nm.spark;

import io.github.q7nm.spark.app.profile.*;
import io.github.q7nm.spark.protocol.payload.ProfilePayload;
import io.github.q7nm.spark.security.MessageSignatureService;
import io.github.q7nm.spark.security.session.*;
import java.security.KeyPairGenerator;
import java.util.*;

public final class ProfileWireCheck {
    private static void check(boolean value,String message) {
        if(!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        for(var scope:ProfileDetails.Visibility.values()) {
            var profile=new ProfileDetails("private description","available",null,scope,42);
            for(boolean contact:new boolean[]{false,true}) {
                boolean allowed=scope==ProfileDetails.Visibility.PUBLIC
                        || scope==ProfileDetails.Visibility.CONTACTS && contact;
                var permitted=ProfileWire.permitted(profile,contact);
                check(permitted.isPresent()==allowed,"Incorrect visibility");
                byte[] plain=ProfileWire.encode(permitted);
                var decoded=ProfileWire.decode(plain);
                check(decoded.isPresent()==allowed,"Wire visibility");
                if(allowed) {
                    check(decoded.get().description().equals(profile.description())
                            && decoded.get().status().equals(profile.status())
                            && decoded.get().revision()==42,"Wire profile changed");
                } else check(plain.length==2,"Denied response leaked fields");
            }
        }
        var profile=new ProfileDetails("secret",null,null,ProfileDetails.Visibility.PUBLIC,1);
        byte[] response=ProfileWire.encode(Optional.<ProfileDetails>of(profile));
        try {
            ProfileWire.decode(Arrays.copyOf(response,response.length+1));
            throw new AssertionError("Trailing bytes accepted");
        } catch(java.io.IOException expected) {}
        byte[] a=new byte[32],b=new byte[32];
        new java.security.SecureRandom().nextBytes(a);
        new java.security.SecureRandom().nextBytes(b);
        var sender=new SessionKeys(a,b);
        var receiver=new SessionKeys(b,a);
        var owner=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var stranger=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signatures=new MessageSignatureService();
        var encryption=new EncryptionService();
        String source="a".repeat(64),destination="b".repeat(64),id="profile-result-v1:"+UUID.randomUUID();
        byte[] encrypted=encryption.encrypt(sender,id,source,destination,response);
        byte[] sig=signatures.sign(owner.getPrivate(),id,source,destination,encrypted);
        var packet=new ProfilePayload(encrypted,sig);
        check(signatures.verify(owner.getPublic(),id,source,destination,packet.ciphertext(),packet.signature()),"Valid signature rejected");
        check(!signatures.verify(stranger.getPublic(),id,source,destination,encrypted,sig),"Foreign signer accepted");
        check(!signatures.verify(owner.getPublic(),id+"x",source,destination,encrypted,sig),"Replayed challenge accepted");
        check(!signatures.verify(owner.getPublic(),id,source,"c".repeat(64),encrypted,sig),"Foreign recipient accepted");
        check(Arrays.equals(response,encryption.decrypt(receiver,id,source,destination,encrypted)),"Encrypted profile mismatch");
        encrypted[encrypted.length-1]^=1;
        check(!signatures.verify(owner.getPublic(),id,source,destination,encrypted,sig),"Tampered profile accepted");
        System.out.println("SPARK profile wire privacy and challenge signature checks passed");
    }
}
