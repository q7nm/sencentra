package io.github.q7nm.spark.gui.settings;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.gui.dialogs.GtkPanels;
import io.github.q7nm.spark.gui.settings.pages.*;
import io.github.q7nm.spark.gui.settings.widgets.SettingsForm;
import org.gnome.gtk.*;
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
        Label title=label("Settings");
        title.addCssClass("title-2");
        title.setMarginBottom(16);
        panel.navigation.append(title);
        add("Network","network-wired-symbolic",new NetworkSettingsPage(form)::show);
        add("Privacy","changes-prevent-symbolic",new PrivacySettingsPage(form)::show);
        add("Notifications","preferences-system-notifications-symbolic",new NotificationsSettingsPage(form)::show);
        add("Relay","network-transmit-receive-symbolic",new RelaySettingsPage(form)::show);
        add("Files and storage","drive-harddisk-symbolic",new StorageSettingsPage(form)::show);
        add("Backups","document-save-symbolic",()->new BackupSettingsPage(panel,runtime).show());
        add("Security","security-high-symbolic",new SecuritySettingsPage(form)::show);
        select(sections.keySet().iterator().next());
    }
    private void add(String title,String iconName,Runnable page) {
        Button button=new Button();
        Label caption=label(title);
        caption.setXalign(0);
        caption.setHexpand(true);
        Box row=new Box(Orientation.HORIZONTAL,10);
        var theme=IconTheme.getForDisplay(panel.window.getDisplay());
        Image icon=Image.fromIconName(theme.hasIcon(iconName)?iconName:
                theme.hasIcon("preferences-system-symbolic")?"preferences-system-symbolic":null);
        icon.setPixelSize(18);
        icon.setSizeRequest(18,18);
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
