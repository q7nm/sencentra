package io.github.q7nm.spark.gui.settings;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;
import io.github.q7nm.spark.gui.settings.pages.AppearanceSettingsPage;
import io.github.q7nm.spark.gui.settings.pages.NetworkSettingsPage;
import io.github.q7nm.spark.gui.settings.pages.PrivacySettingsPage;
import io.github.q7nm.spark.gui.settings.pages.NotificationsSettingsPage;
import io.github.q7nm.spark.gui.settings.pages.RelaySettingsPage;
import io.github.q7nm.spark.gui.settings.pages.StorageSettingsPage;
import io.github.q7nm.spark.gui.settings.pages.BackupSettingsPage;
import io.github.q7nm.spark.gui.settings.pages.SecuritySettingsPage;
import io.github.q7nm.spark.gui.settings.widgets.SettingsForm;
import io.github.q7nm.spark.gui.widgets.SparkIcons;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.Image;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import java.util.LinkedHashMap;
import java.util.Map;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

public final class GtkSettings {
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final SettingsForm form;
    private final Map<Button,Runnable> sections=new LinkedHashMap<>();

    public GtkSettings(GtkPanels.Panel panel,NodeRuntime runtime,Runnable changed) {
        this.panel=panel;this.runtime=runtime;
        this.form=new SettingsForm(panel,runtime,changed);
    }
    public void show() {
        clear(panel.navigation);
        sections.clear();
        add("Appearance",Image.fromIconName("weather-clear-symbolic"),new AppearanceSettingsPage(form)::show);
        add("Network",SparkIcons.Kind.NETWORK,new NetworkSettingsPage(form)::show);
        add("Privacy",SparkIcons.Kind.PRIVACY,new PrivacySettingsPage(form)::show);
        add("Notifications",SparkIcons.Kind.BELL,new NotificationsSettingsPage(form)::show);
        add("Relay",SparkIcons.Kind.RELAY,new RelaySettingsPage(form)::show);
        add("Files and storage",SparkIcons.Kind.STORAGE,new StorageSettingsPage(form)::show);
        add("Backups",SparkIcons.Kind.BACKUP,()->new BackupSettingsPage(panel,runtime).show());
        add("Security",SparkIcons.Kind.SECURITY,new SecuritySettingsPage(form)::show);
        select(sections.keySet().iterator().next());
    }
    private void add(String title,SparkIcons.Kind kind,Runnable page) {
        add(title,SparkIcons.create(kind),page);
    }
    private void add(String title,Image icon,Runnable page) {
        Button button=new Button();
        Label caption=label(title);
        caption.setXalign(0);
        caption.setHexpand(true);
        Box row=new Box(Orientation.HORIZONTAL,10);
        row.append(icon);
        row.append(caption);
        button.setChild(row);
        button.setHexpand(true);
        button.addCssClass("flat");
        button.addCssClass("spark-settings-nav");
        panel.navigation.append(button);
        sections.put(button,page);
        button.onClicked(()->select(button));
    }
    private void select(Button button) {
        if(panel.busy||panel.closed)return;
        sections.keySet().forEach(item->{
            item.removeCssClass("spark-selected");
        });
        button.addCssClass("spark-selected");
        sections.get(button).run();
    }
}
