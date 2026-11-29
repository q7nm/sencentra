package io.github.q7nm.spark.packaging;

import java.sql.DriverManager;
import java.util.Arrays;
import org.gnome.gtk.*;
import org.gnome.gio.ApplicationFlags;
import org.gnome.glib.GLib;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

/** Runs without reading or creating a user's SPARK profile. */
public final class PackageCheck {
    private PackageCheck(){}
    public static void main(String[] args)throws Exception{
        Class.forName("org.sqlite.JDBC");
        try(var db=DriverManager.getConnection("jdbc:sqlite::memory:");var stmt=db.createStatement();
            var row=stmt.executeQuery("SELECT 1")){
            if(!row.next()||row.getInt(1)!=1)throw new IllegalStateException("SQLite smoke check");
        }
        var argon=new Argon2BytesGenerator();
        argon.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withSalt(new byte[16]).withMemoryAsKB(32).withIterations(2).build());
        byte[] key=new byte[32];
        argon.generateBytes(new byte[]{1,2,3},key);
        if(Arrays.equals(key,new byte[32]))throw new IllegalStateException("Argon2 smoke check");
        Arrays.fill(key,(byte)0);
        // Verify native library loading and the minimum API needed by FileDialog.
        if(Gtk.getMajorVersion()!=4||Gtk.getMinorVersion()<10)
            throw new IllegalStateException("GTK 4.10 or later is required");
        FileDialog.getType();
        if(System.getProperty("os.name","").toLowerCase(java.util.Locale.ROOT).contains("mac")
                && !Arrays.asList(args).contains("--gui")){
            if(!java.awt.GraphicsEnvironment.isHeadless())throw new IllegalStateException("macOS AWT must be headless");
            var image=new java.awt.image.BufferedImage(2,2,java.awt.image.BufferedImage.TYPE_INT_ARGB);
            var graphics=image.createGraphics();
            try{graphics.fillRect(0,0,2,2);}finally{graphics.dispose();image.flush();}
        }
        if(Arrays.asList(args).contains("--gui")){
            var clicked=new java.util.concurrent.atomic.AtomicBoolean();
            Application application=new Application(io.github.q7nm.spark.gui.GtkApplication.APPLICATION_ID,ApplicationFlags.NON_UNIQUE);
            application.onActivate(()->{
                ApplicationWindow window=new ApplicationWindow(application);
                window.setTitle("SPARK package check");
                Button button=Button.withLabel("SPARK");
                window.setChild(button);
                button.onClicked(()->{clicked.set(true);window.close();});
                window.present();
                io.github.q7nm.spark.gui.MacWindowActivation.activateAfterPresent();
                GLib.timeoutAdd(GLib.PRIORITY_DEFAULT,400,()->{
                    if(!button.getMapped())return true;
                    button.emitClicked();
                    return false;
                });
                GLib.timeoutAdd(GLib.PRIORITY_DEFAULT,15000,()->{
                    if(!clicked.get())window.close();
                    return false;
                });
            });
            if(application.run(new String[0])!=0||!clicked.get())
                throw new IllegalStateException("GTK mapped window and clicked signal smoke check");
        }
        System.out.println("SPARK package check passed; GTK "+Gtk.getMajorVersion()+"."+Gtk.getMinorVersion());
        String marker=System.getenv("SPARK_PACKAGE_CHECK_MARKER");
        if(marker!=null)java.nio.file.Files.writeString(java.nio.file.Path.of(marker),"OK");
    }
}
