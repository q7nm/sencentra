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
        if(Arrays.asList(args).contains("--gui")){
            Application application=new Application("io.github.q7nm.spark.packagecheck",ApplicationFlags.NON_UNIQUE);
            application.onActivate(()->{
                ApplicationWindow window=new ApplicationWindow(application);
                window.setTitle("SPARK package check");
                window.setChild(new Label("SPARK"));
                window.present();
                GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,400,()->{window.close();return false;});
            });
            if(application.run(new String[0])!=0)throw new IllegalStateException("GTK window smoke check");
        }
        System.out.println("SPARK package check passed; GTK "+Gtk.getMajorVersion()+"."+Gtk.getMinorVersion());
        String marker=System.getenv("SPARK_PACKAGE_CHECK_MARKER");
        if(marker!=null)java.nio.file.Files.writeString(java.nio.file.Path.of(marker),"OK");
    }
}
