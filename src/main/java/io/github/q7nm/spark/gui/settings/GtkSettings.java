package io.github.q7nm.spark.gui.settings;

import io.github.q7nm.spark.app.NodeApi;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;
import io.github.q7nm.spark.gui.settings.pages.*;
import io.github.q7nm.spark.gui.settings.widgets.SettingsForm;
import io.github.q7nm.spark.gui.widgets.SparkIcons;

import java.util.ArrayList;
import org.gnome.gtk.*;
import java.util.LinkedHashMap;
import java.util.Map;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

public final class GtkSettings {
    private final GtkPanels.Panel panel;
    private final NodeApi runtime;
    private final SettingsForm form;
    private final Map<Button,Runnable> sections=new LinkedHashMap<>();
    private Button selected;

    public GtkSettings(GtkPanels.Panel panel,NodeApi runtime,Runnable changed) {
        this.panel=panel;this.runtime=runtime;
        this.form=new SettingsForm(panel,runtime,changed);
    }
    public void show() {
        clear(panel.navigation);
        sections.clear();
        Label title=label("Settings");
        title.addCssClass("title-2");
        title.setMarginBottom(16);
        panel.navigation.append(title);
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
        Button button=new Button();
        Label caption=label(title);
        caption.setXalign(0);
        caption.setHexpand(true);
        Box row=new Box(Orientation.HORIZONTAL,10);
        var icon=SparkIcons.create(kind);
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
        var order=new ArrayList<>(sections.keySet());
        panel.settingsDirection(selected==null||order.indexOf(button)>=order.indexOf(selected));
        selected=button;
        sections.keySet().forEach(item->{
            item.removeCssClass("spark-selected");
        });
        button.addCssClass("spark-selected");
        sections.get(button).run();
    }
}
