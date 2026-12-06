package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.app.profile.*;
import io.github.q7nm.sencentra.protocol.payload.ProfilePayload;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.session.*;

import java.io.IOException;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.util.*;

public final class ProfileWireCheck {

        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        public static void main(String[] args) throws Exception {
                for (var scope : ProfileDetails.Visibility.values()) {
                        var profile = new ProfileDetails("private description", "available", null, scope, 42);
                        for (boolean contact : new boolean[] { false, true }) {
                                boolean allowed = scope == ProfileDetails.Visibility.PUBLIC
                                                || scope == ProfileDetails.Visibility.CONTACTS && contact;
                                var permitted = ProfileWire.permitted(profile, contact);
                                check(permitted.isPresent() == allowed, "Incorrect visibility");
                                byte[] plain = ProfileWire.encode(permitted);
                                var decoded = ProfileWire.decode(plain);
                                check(decoded.isPresent() == allowed, "Wire visibility");
                                if (allowed) {
                                        check(decoded.get().description().equals(profile.description())
                                                        && decoded.get().status().equals(profile.status())
                                                        && decoded.get().revision() == 42, "Wire profile changed");
                                } else
                                        check(plain.length == 2, "Denied response leaked fields");
                        }
                }
                var profile = new ProfileDetails("secret", null, null, ProfileDetails.Visibility.PUBLIC, 1);
                byte[] response = ProfileWire.encode(Optional.<ProfileDetails>of(profile));
                try {
                        ProfileWire.decode(Arrays.copyOf(response, response.length + 1));
                        throw new AssertionError("Trailing bytes accepted");
                } catch (IOException expected) {
                }
                byte[] a = new byte[32], b = new byte[32];
                new SecureRandom().nextBytes(a);
                new SecureRandom().nextBytes(b);
                var sender = new SessionKeys(a, b);
                var receiver = new SessionKeys(b, a);
                var owner = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                var stranger = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                var signatures = new MessageSignatureService();
                var encryption = new EncryptionService();
                String source = "a".repeat(64), destination = "b".repeat(64),
                                id = "profile-result-v1:" + UUID.randomUUID();
                byte[] encrypted = encryption.encrypt(sender, id, source, destination, response);
                byte[] sig = signatures.sign(owner.getPrivate(), id, source, destination, encrypted);
                var packet = new ProfilePayload(encrypted, sig);
                check(signatures.verify(owner.getPublic(), id, source, destination, packet.ciphertext(),
                                packet.signature()),
                                "Valid signature rejected");
                check(!signatures.verify(stranger.getPublic(), id, source, destination, encrypted, sig),
                                "Foreign signer accepted");
                check(!signatures.verify(owner.getPublic(), id + "x", source, destination, encrypted, sig),
                                "Replayed challenge accepted");
                check(!signatures.verify(owner.getPublic(), id, source, "c".repeat(64), encrypted, sig),
                                "Foreign recipient accepted");
                check(Arrays.equals(response, encryption.decrypt(receiver, id, source, destination, encrypted)),
                                "Encrypted profile mismatch");
                encrypted[encrypted.length - 1] ^= 1;
                check(!signatures.verify(owner.getPublic(), id, source, destination, encrypted, sig),
                                "Tampered profile accepted");
                var cache = new ProfileCache(1, 8);
                var photo = new ProfileDetails(null, null, new byte[] { 1, 2, 3 }, ProfileDetails.Visibility.LOCAL, 1);
                var same = new ProfileDetails(null, null, new byte[] { 1, 2, 3 }, ProfileDetails.Visibility.LOCAL, 1);
                check(cache.update(source, Optional.of(photo)), "Initial profile not published");
                check(!cache.update(source, Optional.of(same)), "Identical profile published again");
                check(cache.observe(source).details().orElseThrow() == photo,
                                "Identical profile replaced cached instance");
                check(cache.update(destination, Optional.of(profile)), "Other profile not published");
                check(cache.observe(source).details().isEmpty() && cache.observe(source).avatarKnown()
                                && !cache.observe(source).avatarAbsent(), "Evicted photo treated as deletion");
                check(cache.update(source,
                                Optional.of(new ProfileDetails(null, null, null, ProfileDetails.Visibility.LOCAL, 2))),
                                "Avatar removal not published");
                cache.update(destination, Optional.of(profile));
                check(cache.observe(source).avatarAbsent() && !cache.observe(source).withdrawn(),
                                "Removal lost on eviction");
                check(cache.update(source, Optional.empty()), "Privacy withdrawal not published");
                check(cache.observe(source).withdrawn() && cache.observe(source).avatarAbsent(),
                                "Withdrawal not retained");
                check(!cache.update(source, Optional.empty()), "Repeated withdrawal published");
                cache.update(source, Optional.of(photo));
                check(cache.observe(source).avatarKnown() && !cache.observe(source).avatarAbsent(),
                                "New avatar not restored");
                cache.clear();
                check(!cache.observe(source).avatarKnown() && !cache.observe(source).avatarAbsent(),
                                "Cache clear retained state");
                System.out.println(
                                "Sencentra profile wire privacy, challenge signature and confirmed avatar cache checks passed");
        }
}
