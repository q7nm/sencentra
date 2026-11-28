package io.github.q7nm.spark;

import io.github.q7nm.spark.app.profile.*;
import io.github.q7nm.spark.files.image.ImageCompression;
import io.github.q7nm.spark.security.vault.VaultManager;
import io.github.q7nm.spark.storage.*;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class ProfileCheck {
    private static void check(boolean value,String message) {
        if(!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("spark-profile-check-");
        char[] password="profile-password".toCharArray();
        String id="a".repeat(64);
        try(var vault=new VaultManager(root.resolve("vault.bin"))) {
            vault.create(password);
            var database=new DatabaseManager(root.resolve("spark.db"));
            database.initialize();
            var settings=new SettingsStorage(database);
            settings.saveSetting("profile_name","Existing name");
            var changes=new AtomicInteger();
            var service=new ProfileService(id,settings,vault,changes::incrementAndGet);
            check(service.get().visibility()==ProfileDetails.Visibility.CONTACTS && service.get().revision()==0,"Defaults");
            var text=service.updateText("Описание\nprofile","Available",ProfileDetails.Visibility.LOCAL);
            check(text.revision()>0 && changes.get()==1,"Text update");
            try {
                service.updateText("a".repeat(501),"",ProfileDetails.Visibility.PUBLIC);
                throw new AssertionError("Oversized text accepted");
            } catch(IllegalArgumentException expected) {}
            check(service.get().revision()==text.revision(),"Invalid update changed revision");
            var image=new BufferedImage(640,480,BufferedImage.TYPE_INT_ARGB);
            var random=new Random(42);
            for(int y=0;y<480;y++) for(int x=0;x<640;x++) image.setRGB(x,y,random.nextInt());
            Path png=root.resolve("avatar.png");
            check(ImageIO.write(image,"png",png.toFile()),"PNG writer missing");
            image.flush();
            var imported=service.importAvatar(png);
            byte[] avatar=imported.avatar();
            check(avatar.length<=128*1024 && imported.revision()>text.revision(),"Avatar bound/revision");
            ImageCompression.validateProfileAvatar(avatar);
            var decoded=ImageIO.read(new ByteArrayInputStream(avatar));
            check(decoded.getWidth()<=256 && decoded.getHeight()<=256 && decoded.getColorModel().hasAlpha(),"Avatar geometry");
            decoded.flush();
            byte[] original=avatar.clone();
            avatar[0]^=1;
            check(Arrays.equals(original,service.get().avatar()),"Mutable avatar");
            Path invalid=Files.writeString(root.resolve("invalid.jpg"),"not an image");
            try {
                service.importAvatar(invalid);
                throw new AssertionError("Invalid image accepted");
            } catch(java.io.IOException expected) {}
            check(changes.get()==2,"Invalid avatar emitted event");
            String sealed=settings.findSetting(ProfileService.SETTING).orElseThrow();
            check(!sealed.contains("Available") && !sealed.contains("Описание"),"Plain profile persisted");
            var restored=new ProfileService(id,settings,vault,()->{});
            check(restored.get().description().equals(text.description()) && restored.get().status().equals(text.status())
                    && restored.get().visibility()==ProfileDetails.Visibility.LOCAL
                    && restored.get().revision()==imported.revision()
                    && Arrays.equals(original,restored.get().avatar()),"Profile persistence");
            try {
                new ProfileService("b".repeat(64),settings,vault,()->{});
                throw new AssertionError("Foreign profile context accepted");
            } catch(java.security.GeneralSecurityException expected) {}
            restored.clearAvatar();
            check(restored.get().avatar()==null && restored.get().revision()>imported.revision(),"Avatar removal");
            check(settings.findSetting("profile_name").orElseThrow().equals("Existing name"),"Existing name changed");
            settings.saveSetting(ProfileService.SETTING,"invalid");
            try {
                new ProfileService(id,settings,vault,()->{});
                throw new AssertionError("Damaged profile accepted");
            } catch(java.io.IOException | java.security.GeneralSecurityException expected) {}
            System.out.println("SPARK encrypted local profile, avatar bounds and persistence checks passed");
        } finally {
            Arrays.fill(password,'\0');
            try(var paths=Files.walk(root)) {
                for(Path p:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }
}
