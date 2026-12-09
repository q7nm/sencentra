package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.q7nm.sencentra.app.profile.ProfileCache;
import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.app.profile.ProfileWire;
import io.github.q7nm.sencentra.protocol.payload.ProfilePayload;
import io.github.q7nm.sencentra.security.MessageSignatureService;
import io.github.q7nm.sencentra.security.session.EncryptionService;
import io.github.q7nm.sencentra.security.session.SessionKeys;

@Tag("unit")
@Tag("profile-network")
@Timeout(180)
final class ProfileWireTest {

    @Test
    void roundTripsSignedProfilesAndRejectsMalformedPayloads() throws Exception {
        for (var scope : ProfileDetails.Visibility.values()) {
            var profile = new ProfileDetails("private description", "available", null, scope, 42);
            for (boolean contact : new boolean[] { false, true }) {
                boolean allowed = scope == ProfileDetails.Visibility.PUBLIC
                        || scope == ProfileDetails.Visibility.CONTACTS && contact;
                var permitted = ProfileWire.permitted(profile, contact);
                assertTrue(permitted.isPresent() == allowed, "Incorrect visibility");
                byte[] plain = ProfileWire.encode(permitted);
                var decoded = ProfileWire.decode(plain);
                assertTrue(decoded.isPresent() == allowed, "Wire visibility");
                if (allowed) {
                    assertTrue(decoded.get().description().equals(profile.description())
                            && decoded.get().status().equals(profile.status()) && decoded.get().revision() == 42,
                            "Wire profile changed");
                } else
                    assertTrue(plain.length == 2, "Denied response leaked fields");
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
        String source = "a".repeat(64), destination = "b".repeat(64), id = "profile-result-v1:" + UUID.randomUUID();
        byte[] encrypted = encryption.encrypt(sender, id, source, destination, response);
        byte[] sig = signatures.sign(owner.getPrivate(), id, source, destination, encrypted);
        var packet = new ProfilePayload(encrypted, sig);
        assertTrue(
                signatures.verify(owner.getPublic(), id, source, destination, packet.ciphertext(), packet.signature()),
                "Valid signature rejected");
        assertTrue(!signatures.verify(stranger.getPublic(), id, source, destination, encrypted, sig),
                "Foreign signer accepted");
        assertTrue(!signatures.verify(owner.getPublic(), id + "x", source, destination, encrypted, sig),
                "Replayed challenge accepted");
        assertTrue(!signatures.verify(owner.getPublic(), id, source, "c".repeat(64), encrypted, sig),
                "Foreign recipient accepted");
        assertTrue(Arrays.equals(response, encryption.decrypt(receiver, id, source, destination, encrypted)),
                "Encrypted profile mismatch");
        encrypted[encrypted.length - 1] ^= 1;
        assertTrue(!signatures.verify(owner.getPublic(), id, source, destination, encrypted, sig),
                "Tampered profile accepted");
        var cache = new ProfileCache(1, 8);
        var photo = new ProfileDetails(null, null, new byte[] { 1, 2, 3 }, ProfileDetails.Visibility.LOCAL, 1);
        var same = new ProfileDetails(null, null, new byte[] { 1, 2, 3 }, ProfileDetails.Visibility.LOCAL, 1);
        assertTrue(cache.update(source, Optional.of(photo)), "Initial profile not published");
        assertTrue(!cache.update(source, Optional.of(same)), "Identical profile published again");
        assertTrue(cache.observe(source).details().orElseThrow() == photo,
                "Identical profile replaced cached instance");
        assertTrue(cache.update(destination, Optional.of(profile)), "Other profile not published");
        assertTrue(cache.observe(source).details().isEmpty() && cache.observe(source).avatarKnown()
                && !cache.observe(source).avatarAbsent(), "Evicted photo treated as deletion");
        assertTrue(
                cache.update(source,
                        Optional.of(new ProfileDetails(null, null, null, ProfileDetails.Visibility.LOCAL, 2))),
                "Avatar removal not published");
        cache.update(destination, Optional.of(profile));
        assertTrue(cache.observe(source).avatarAbsent() && !cache.observe(source).withdrawn(),
                "Removal lost on eviction");
        assertTrue(cache.update(source, Optional.empty()), "Privacy withdrawal not published");
        assertTrue(cache.observe(source).withdrawn() && cache.observe(source).avatarAbsent(),
                "Withdrawal not retained");
        assertTrue(!cache.update(source, Optional.empty()), "Repeated withdrawal published");
        cache.update(source, Optional.of(photo));
        assertTrue(cache.observe(source).avatarKnown() && !cache.observe(source).avatarAbsent(),
                "New avatar not restored");
        cache.clear();
        assertTrue(!cache.observe(source).avatarKnown() && !cache.observe(source).avatarAbsent(),
                "Cache clear retained state");
    }
}
