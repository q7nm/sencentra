package io.github.q7nm.sencentra.app;

import static io.github.q7nm.sencentra.app.LoopbackNode.assertNoTraffic;
import static io.github.q7nm.sencentra.app.LoopbackNode.relay;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.app.profile.ProfileDetails.Visibility;

@Tag("integration")
@Tag("profile-network")
@Timeout(120)
final class ProfileNetworkIT {

    @Test
    void profileVisibilityIsAuthenticatedAndDoesNotPersistPlaintextOrCreateRelayObjects(@TempDir Path root)
            throws Exception {
        try (var owner = new LoopbackNode(root, "owner", "127.0.0.2");
                var relay = new LoopbackNode(root, "relay");
                var requester = new LoopbackNode(root, "requester", "127.0.0.2")) {
            relay(owner, relay, requester);
            String secret = "private profile test description";
            var profile = owner.node().getProfileService();
            profile.updateText(secret, null, Visibility.CONTACTS);
            assertTrue(requestProfile(requester, owner).isEmpty());
            long deniedAt = System.nanoTime();
            assertTrue(requester.node().getCachedPeerProfile(owner.id()).isEmpty());

            owner.node().getContactService().addContact(requester.id(), "authorized");
            Path avatar = root.resolve("avatar.png");
            var picture = new BufferedImage(512, 512, BufferedImage.TYPE_INT_RGB);
            var random = new Random(817);
            for (int y = 0; y < picture.getHeight(); y++)
                for (int x = 0; x < picture.getWidth(); x++)
                    picture.setRGB(x, y, random.nextInt());
            assertTrue(ImageIO.write(picture, "png", avatar.toFile()));
            byte[] expected = profile.importAvatar(avatar).avatar();
            assertTrue(expected != null && expected.length > 128 * 1024 && expected.length <= 384 * 1024);
            awaitReplyInterval(deniedAt);
            var available = requestProfile(requester, owner).orElseThrow();
            long sharedAt = System.nanoTime();
            assertEquals(secret, available.description());
            assertArrayEquals(expected, available.avatar());
            assertTrue(requester.node().getCachedPeerProfile(owner.id()).isPresent());

            profile.updateText(secret, null, Visibility.LOCAL);
            awaitReplyInterval(sharedAt);
            assertTrue(requestProfile(requester, owner).isEmpty());
            assertTrue(requester.node().getCachedPeerProfile(owner.id()).isEmpty());
            profile.updateText(secret, null, Visibility.PUBLIC);
            var publicProfile = requestProfile(relay, owner).orElseThrow();
            assertEquals(secret, publicProfile.description());
            assertFalse(requester.node().isConnected(owner.id()));
            assertNoTraffic(owner, relay, requester);
            for (var node : new LoopbackNode[] { owner, relay, requester })
                assertEquals(0,
                        node.count("SELECT COUNT(*) FROM settings WHERE setting_value LIKE ?", "%" + secret + "%"));
            for (var node : new LoopbackNode[] { relay, requester })
                assertEquals(0, node.count("SELECT COUNT(*) FROM settings WHERE setting_key='profile_details_v1'"));
        }
    }

    private static Optional<ProfileDetails> requestProfile(LoopbackNode requester, LoopbackNode owner)
            throws Exception {
        return requester.node().requestPeerProfile(owner.id()).toCompletableFuture().get(40, TimeUnit.SECONDS);
    }

    private static void awaitReplyInterval(long receivedAt) throws InterruptedException {
        long remaining = TimeUnit.SECONDS.toNanos(5) - (System.nanoTime() - receivedAt);
        TimeUnit.NANOSECONDS.sleep(remaining);
    }
}
