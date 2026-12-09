package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.app.profile.ProfileCacheStorage;
import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.app.profile.ProfileRefreshQueue;
import io.github.q7nm.sencentra.app.profile.ProfileService;
import io.github.q7nm.sencentra.config.ProfileLimits;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.security.vault.VaultManager;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.SettingsStorage;

@Tag("component")
@Tag("profile")
@Timeout(180)
final class ProfileTest {

    @Test
    void importsRasterAndVectorAvatarsWithinSizeLimits(@TempDir Path root) throws Exception {
        Path large = root.resolve("large-avatar.png");
        BufferedImage photo = new BufferedImage(4200, 4100, BufferedImage.TYPE_INT_RGB);
        photo.setRGB(2100, 2050, 0xffffff);
        assertTrue(ImageIO.write(photo, "png", large.toFile()), "Large PNG writer");
        photo.flush();
        byte[] resized = ImageCompression.profileAvatar(large);
        ImageCompression.validateProfileAvatar(resized);
        BufferedImage small = ImageIO.read(new ByteArrayInputStream(resized));
        assertTrue(
                small.getWidth() == ProfileLimits.MAX_AVATAR_EDGE && small.getHeight() <= ProfileLimits.MAX_AVATAR_EDGE,
                "Large avatar resized");
        small.flush();
        Path svg = Files.writeString(root.resolve("avatar.svg"), """
                <svg xmlns="http://www.w3.org/2000/svg" width="1024" height="1024" viewBox="0 0 64 64">
                  <circle cx="32" cy="32" r="30" fill="#6699cc"/>
                </svg>
                """);
        byte[] raster = ImageCompression.profileAvatar(svg);
        ImageCompression.validateProfileAvatar(raster);
        BufferedImage icon = ImageIO.read(new ByteArrayInputStream(raster));
        assertTrue(
                icon.getWidth() == ProfileLimits.MAX_AVATAR_EDGE && icon.getHeight() == ProfileLimits.MAX_AVATAR_EDGE
                        && icon.getColorModel().hasAlpha()
                        && (icon.getRGB(icon.getWidth() / 2, icon.getHeight() / 2) & 0x00ffffff) == 0x6699cc,
                "SVG rendered with color and alpha");
        icon.flush();
        for (String invalidSvg : List.of(
                "<!DOCTYPE svg [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><svg xmlns='http://www.w3.org/2000/svg'>&x;</svg>",
                "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>",
                "<svg xmlns='http://www.w3.org/2000/svg'><image href='file:///etc/passwd'/></svg>",
                "<svg xmlns='http://www.w3.org/2000/svg'><style>@import 'https://example.com/a.css';</style></svg>")) {
            Files.writeString(svg, invalidSvg);
            try {
                ImageCompression.profileAvatar(svg);
                throw new AssertionError("Unsafe SVG accepted");
            } catch (IOException expected) {
            }
        }
    }

    @Test
    void persistsEncryptedProfilesAndLimitsRefresh(@TempDir Path root) throws Exception {
        char[] password = "profile-password".toCharArray();
        String id = "a".repeat(64);
        try (var vault = new VaultManager(root.resolve("vault.bin"))) {
            vault.create(password);
            var database = new DatabaseManager(root.resolve("sencentra.db"));
            database.initialize();
            var settings = new SettingsStorage(database);
            settings.saveSetting("profile_name", "Existing name");
            var changes = new AtomicInteger();
            var service = new ProfileService(id, settings, vault, changes::incrementAndGet);
            assertTrue(
                    service.get().visibility() == ProfileDetails.Visibility.CONTACTS && service.get().revision() == 0,
                    "Defaults");
            var text = service.updateText("Описание\nprofile", "Available", ProfileDetails.Visibility.LOCAL);
            assertTrue(text.revision() > 0 && changes.get() == 1, "Text update");
            try {
                service.updateText("a".repeat(501), "", ProfileDetails.Visibility.PUBLIC);
                throw new AssertionError("Oversized text accepted");
            } catch (IllegalArgumentException expected) {
            }
            assertTrue(service.get().revision() == text.revision(), "Invalid update changed revision");
            var image = new BufferedImage(640, 480, BufferedImage.TYPE_INT_ARGB);
            var random = new Random(42);
            for (int y = 0; y < 480; y++)
                for (int x = 0; x < 640; x++)
                    image.setRGB(x, y, random.nextInt());
            Path png = root.resolve("avatar.png");
            assertTrue(ImageIO.write(image, "png", png.toFile()), "PNG writer missing");
            image.flush();
            var imported = service.importAvatar(png);
            byte[] avatar = imported.avatar();
            assertTrue(avatar.length > 128 * 1024 && avatar.length <= ProfileLimits.MAX_AVATAR_BYTES
                    && imported.revision() > text.revision(), "Avatar bound/revision");
            ImageCompression.validateProfileAvatar(avatar);
            var decoded = ImageIO.read(new ByteArrayInputStream(avatar));
            assertTrue(decoded.getWidth() > 256 && decoded.getWidth() <= ProfileLimits.MAX_AVATAR_EDGE
                    && decoded.getHeight() <= ProfileLimits.MAX_AVATAR_EDGE && decoded.getColorModel().hasAlpha(),
                    "Avatar geometry");
            decoded.flush();
            byte[] original = avatar.clone();
            avatar[0] ^= 1;
            assertTrue(Arrays.equals(original, service.get().avatar()), "Mutable avatar");
            Path invalid = Files.writeString(root.resolve("invalid.jpg"), "not an image");
            try {
                service.importAvatar(invalid);
                throw new AssertionError("Invalid image accepted");
            } catch (IOException expected) {
            }
            assertTrue(changes.get() == 2, "Invalid avatar emitted event");
            String sealed = settings.findSetting(ProfileService.SETTING).orElseThrow();
            assertTrue(!sealed.contains("Available") && !sealed.contains("Описание"), "Plain profile persisted");
            var restored = new ProfileService(id, settings, vault, () -> {
            });
            assertTrue(restored.get().description().equals(text.description())
                    && restored.get().status().equals(text.status())
                    && restored.get().visibility() == ProfileDetails.Visibility.LOCAL
                    && restored.get().revision() == imported.revision()
                    && Arrays.equals(original, restored.get().avatar()), "Profile persistence");
            try {
                new ProfileService("b".repeat(64), settings, vault, () -> {
                });
                throw new AssertionError("Foreign profile context accepted");
            } catch (GeneralSecurityException expected) {
            }
            restored.clearAvatar();
            assertTrue(restored.get().avatar() == null && restored.get().revision() > imported.revision(),
                    "Avatar removal");
            assertTrue(settings.findSetting("profile_name").orElseThrow().equals("Existing name"),
                    "Existing name changed");
            settings.saveSetting(ProfileService.SETTING, "invalid");
            try {
                new ProfileService(id, settings, vault, () -> {
                });
                throw new AssertionError("Damaged profile accepted");
            } catch (IOException | GeneralSecurityException expected) {
            }
            String peer = "b".repeat(64);
            var cacheStorage = new ProfileCacheStorage(database, vault, id);
            cacheStorage.save(peer, imported);
            var cached = new ProfileCacheStorage(database, vault, id).load(p -> false).get(peer);
            assertTrue(cached != null && Arrays.equals(cached.avatar(), original)
                    && cached.revision() == imported.revision(), "Remote profile cache restart");
            String cacheKey = "profile_cache_v1_" + peer;
            String encrypted = settings.findSetting(cacheKey).orElseThrow();
            assertTrue(!encrypted.contains("Available"), "Remote profile cache plaintext");
            settings.saveSetting("profile_cache_v1_" + "c".repeat(64), encrypted);
            assertTrue(cacheStorage.load(p -> false).size() == 1, "Remote cache identity binding");
            cacheStorage.remove(peer);
            assertTrue(cacheStorage.load(p -> false).isEmpty(), "Remote profile withdrawal persisted");
            cacheStorage.save(peer, imported);
            assertTrue(cacheStorage.load(p -> p.equals(peer)).isEmpty() && settings.findSetting(cacheKey).isEmpty(),
                    "Blocked cached profile survived startup");
            for (int i = 1; i <= 257; i++)
                cacheStorage.save(String.format(Locale.ROOT, "%064x", i), ProfileDetails.defaults());
            var bounded = cacheStorage.load(p -> false);
            assertTrue(
                    bounded.size() == 256 && !bounded.containsKey(String.format(Locale.ROOT, "%064x", 1))
                            && bounded.containsKey(String.format(Locale.ROOT, "%064x", 257)),
                    "Persistent cache capacity");

            var queue = new ProfileRefreshQueue();
            String first = "1".repeat(64), second = "2".repeat(64), third = "3".repeat(64), denied = "4".repeat(64);
            var requested = new ArrayList<String>();
            var futures = new HashMap<String, CompletableFuture<Void>>();
            Function<String, CompletionStage<Void>> request = p -> {
                requested.add(p);
                var future = new CompletableFuture<Void>();
                futures.put(p, future);
                return future;
            };
            queue.offerBackground(List.of(third));
            queue.offer(List.of(denied, first, second, first));
            for (int i = 0; i < 3; i++)
                queue.tick(p -> !p.equals(denied), request);
            assertTrue(requested.equals(List.of(first, second)), "Profile refresh priority or concurrency");
            futures.get(first).complete(null);
            queue.offer(List.of(first));
            queue.tick(p -> true, request);
            assertTrue(requested.equals(List.of(first, second, third)), "Profile refresh cooldown");
            queue.close();
            queue.offer(List.of(denied));
            queue.tick(p -> true, request);
            assertTrue(requested.size() == 3, "Closed profile refresh queue");
            var failedQueue = new ProfileRefreshQueue();
            var recovered = new ArrayList<String>();
            failedQueue.offer(List.of(first, second, third, denied));
            failedQueue.tick(p -> true, p -> null);
            failedQueue.tick(p -> true, p -> {
                throw new IllegalStateException("Request failed");
            });
            var pending = new CompletableFuture<Void>();
            failedQueue.tick(p -> true, p -> {
                recovered.add(p);
                return pending;
            });
            failedQueue.tick(p -> true, p -> {
                recovered.add(p);
                return pending;
            });
            assertTrue(recovered.equals(List.of(third, denied)), "Failed profile requests leaked pending slots");
            pending.complete(null);
            failedQueue.close();
        } finally {
            Arrays.fill(password, '\0');
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }
}
