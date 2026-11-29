package io.github.q7nm.spark.gui.startup;
import io.github.q7nm.spark.gui.GtkApplication;
import io.github.q7nm.spark.gui.widgets.GtkFileChoice;
import io.github.q7nm.spark.gui.widgets.FormFields;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import io.github.q7nm.spark.gui.widgets.UiUpdates;

import org.gnome.glib.GLib;
import org.gnome.gtk.*;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

public final class GtkRestoreWindow {
    private final ApplicationWindow parent;
    private final ExecutorService worker;
    private final GtkApplication.Restore restore;
    private final Runnable finished;
    private final Window window = new Window();
    private final Box body = new Box(Orientation.VERTICAL,8);
    private final Label status = label("");
    private Path archive, recovery;
    private boolean busy, closed, restored;

    public GtkRestoreWindow(ApplicationWindow parent,ExecutorService worker,GtkApplication.Restore restore,Runnable finished) {
        this.parent=parent;this.worker=worker;this.restore=restore;this.finished=finished;
    }

    public void show() {
        StartupStyle.install(window);
        FormFields.install(window);
        window.setTitle("Restore encrypted backup");
        window.setTransientFor(parent);
        window.setModal(true);
        window.setDestroyWithParent(true);
        window.setDefaultSize(480,600);
        body.addCssClass("spark-dialog");
        body.setSpacing(12);
        body.setMarginTop(20);body.setMarginBottom(20);body.setMarginStart(20);body.setMarginEnd(20);
        var scroll=new ScrolledWindow();
        scroll.setPolicy(PolicyType.NEVER,PolicyType.AUTOMATIC);
        scroll.addCssClass("spark-contact-scroll");
        body.setMarginEnd(20);
        scroll.setOverlayScrolling(false);
        scroll.setVexpand(true);
        scroll.setChild(body);
        Box outer=new Box(Orientation.VERTICAL,6);
        outer.append(scroll);outer.append(status);
        status.setMarginStart(14);status.setMarginEnd(14);status.setMarginBottom(10);
        window.setChild(outer);
        window.onCloseRequest(() -> {
            if(busy)return true;
            if(!closed){closed=true;finished.run();}
            return false;
        });
        Box header=new Box(Orientation.VERTICAL,8);header.setHalign(Align.CENTER);
        Box emblem=new Box(Orientation.VERTICAL,0);emblem.addCssClass("spark-startup-emblem");
        emblem.setSizeRequest(64,64);emblem.setHalign(Align.CENTER);
        var icon=SparkIcons.create(SparkIcons.Kind.BACKUP,34);
        icon.setHalign(Align.CENTER);icon.setValign(Align.CENTER);icon.setVexpand(true);
        emblem.append(icon);header.append(emblem);
        Label title=label("Restore your profile");title.addCssClass("title-2");header.append(title);body.append(header);
        Label intro=label("Restore before unlocking. An existing profile is moved aside, not merged. Never operate two copies of the same identity at once.");
        intro.addCssClass("dim-label");body.append(intro);
        Label archiveHeading=label("Backup archive");archiveHeading.addCssClass("heading");body.append(archiveHeading);
        Box archiveCard=FormFields.card(),archiveRow=new Box(Orientation.VERTICAL,8);
        Label archiveLabel=label("No backup selected");archiveLabel.addCssClass("dim-label");
        archiveRow.append(archiveLabel);
        button(archiveRow,"Choose backup…",() -> choose("Choose encrypted backup",path -> {
            archive=path;archiveLabel.setText(path.toString());
        }));
        FormFields.append(archiveCard,archiveRow);body.append(archiveCard);
        Label authHeading=label("Unlock backup");authHeading.addCssClass("heading");body.append(authHeading);
        Box authentication=FormFields.card();body.append(authentication);
        CheckButton useRecovery=new CheckButton();
        useRecovery.setChild(label("Restore using the separate recovery key file instead of the backup password"));
        FormFields.append(authentication,useRecovery);
        Box passwordBox=new Box(Orientation.VERTICAL,5);
        passwordBox.append(label("Password used when backup was created"));
        PasswordEntry password=new PasswordEntry();password.addCssClass("spark-startup-password");
        passwordBox.append(password);
        Stack authenticationPages=new Stack();
        authenticationPages.setVhomogeneous(false);authenticationPages.setInterpolateSize(true);
        authenticationPages.setTransitionType(StackTransitionType.CROSSFADE);authenticationPages.setTransitionDuration(GtkMotion.SHORT);
        authenticationPages.addNamed(passwordBox,"password");
        Box recoveryBox=new Box(Orientation.VERTICAL,5);
        Label keyLabel=label("No recovery key selected");
        recoveryBox.append(keyLabel);
        button(recoveryBox,"Choose recovery key…",() -> choose("Choose private recovery key",path -> {
            recovery=path;keyLabel.setText(path.toString());
        }));
        recoveryBox.append(label("New master password"));
        PasswordEntry newPassword=new PasswordEntry();newPassword.addCssClass("spark-startup-password");recoveryBox.append(newPassword);
        recoveryBox.append(label("Repeat new master password"));
        PasswordEntry repeat=new PasswordEntry();repeat.addCssClass("spark-startup-password");recoveryBox.append(repeat);
        authenticationPages.addNamed(recoveryBox,"recovery");
        authenticationPages.setVisibleChildName("password");
        FormFields.append(authentication,authenticationPages);
        useRecovery.onToggled(() -> {
            boolean active=useRecovery.getActive();
            authenticationPages.setVisibleChildName(active?"recovery":"password");
            password.setText("");newPassword.setText("");repeat.setText("");
        });
        CheckButton replace=new CheckButton();
        replace.setChild(label("Allow replacing an existing profile (retained separately)"));
        Box options=FormFields.card();FormFields.append(options,replace);body.append(options);
        Box actions=new Box(Orientation.HORIZONTAL,8);actions.setHalign(Align.END);
        Button cancel=button(actions,"Cancel",window::close);cancel.addCssClass("flat");
        Button restoreButton=button(actions,"Restore",() -> {
            if(busy||restored)return;
            boolean recover=useRecovery.getActive(), replaceExisting=replace.getActive();
            if(archive==null||recover&&recovery==null){
                status.setText("Select the required archive and recovery key.");return;
            }
            confirm(window,replaceExisting?"Restore the backup and retain the existing profile separately? Never operate both copies of the same identity.":"Restore the selected encrypted backup? An existing profile will not be replaced.","Restore",()->{
                if(busy||closed||restored)return;
                char[] secret=recover?null:password.getText().toCharArray();
                char[] next=recover?newPassword.getText().toCharArray():null;
                char[] repeated=recover?repeat.getText().toCharArray():null;
                password.setText("");newPassword.setText("");repeat.setText("");
                if(recover&&(next==null||next.length<8||!Arrays.equals(next,repeated))){
                    wipe(next);wipe(repeated);status.setText("New passwords must match and have at least 8 characters.");return;
                }
                wipe(repeated);
                Path file=archive,key=recover?recovery:null;
                busy=true;body.setSensitive(false);status.setText("Verifying and restoring backup…");
                try {
                    worker.execute(() -> {
                        io.github.q7nm.spark.backup.BackupRestore.Result result=null;
                        try { result=restore.restore(file,secret,key,next,replaceExisting); }
                        catch(Exception ignored) {}
                        finally { wipe(secret);wipe(next); }
                        var restoredProfile=result;
                        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,() -> {
                            busy=false;body.setSensitive(true);
                            if(restoredProfile==null)status.setText("Restore failed. Check credentials, archive, disk space and whether a previous profile is already retained.");
                            else {
                                restored=true;clear(body);
                                body.append(label("Profile restored. Unlock it using the backup password or the new password."));
                                if(restoredProfile.previousProfile()!=null){
                                    body.append(label("Previous profile retained at:"));
                                    body.append(copyableLabel(restoredProfile.previousProfile().toString()));
                                }
                                button(body,"Return to unlock",window::close).addCssClass("suggested-action");
                                GtkMotion.fadeIn(body,GtkMotion.SHORT);
                                status.setText("Restore complete.");
                            }
                            return false;
                        });
                    });
                } catch(RuntimeException error){wipe(secret);wipe(next);busy=false;body.setSensitive(true);status.setText("Could not start restore.");}
            });
        });
        restoreButton.addCssClass("suggested-action");
        body.append(actions);
        closeOnEscape(window);
        window.present();GtkMotion.fadeIn(body,GtkMotion.SHORT);
    }

    private void choose(String title,java.util.function.Consumer<Path> done){
        if(busy)return;
        busy=true;body.setSensitive(false);
        try{
            GtkFileChoice.choose(window,title,GtkFileChoice.Mode.OPEN,null,path -> {
                busy=false;body.setSensitive(true);
                if(!closed&&path!=null)done.accept(path);
            });
        }catch(RuntimeException error){busy=false;body.setSensitive(true);status.setText("Could not open chooser.");}
    }

    private static void wipe(char[] value){if(value!=null)Arrays.fill(value,'\0');}
}
