package io.github.q7nm.sencentra.gui.settings.widgets;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.copyableLabel;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;
import static io.github.q7nm.sencentra.i18n.Translations.trn;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.function.Supplier;

import org.gnome.adw.ActionRow;
import org.gnome.adw.ComboRow;
import org.gnome.adw.PreferencesGroup;
import org.gnome.adw.PreferencesRow;
import org.gnome.adw.SwitchRow;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.CheckButton;
import org.gnome.gtk.Entry;
import org.gnome.gtk.Label;
import org.gnome.gtk.ListBox;
import org.gnome.gtk.ListBoxRow;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.SelectionMode;
import org.gnome.gtk.StringList;
import org.gnome.gtk.Widget;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.gui.dialogs.GtkPanels;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.GtkWidgets;
import io.github.q7nm.sencentra.identity.NodeIdentity;

public final class SettingsForm {

    public static final long MIB = 1024L * 1024;
    public static final long DAY = 86_400_000L;
    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Runnable changed;
    private PreferencesGroup group;

    public SettingsForm(GtkPanels.Panel panel, NodeRuntime runtime, Runnable changed) {
        this.panel = panel;
        this.runtime = runtime;
        this.changed = changed;
    }

    public GtkPanels.Panel panel() {
        return panel;
    }

    public NodeRuntime runtime() {
        return runtime;
    }

    public Runnable changed() {
        return changed;
    }

    public void page(String title) {
        panel.beginSettingsPage(title);
        group = null;
        panel.status.setText("");
    }

    public void subpage(String title) {
        panel.openSettingsSubpage(title);
        group = null;
    }

    public void section(String title) {
        var next = new PreferencesGroup();
        next.setTitle(title);
        if (group != null)
            next.setMarginTop(8);
        group = next;
        panel.body.append(group);
    }

    private PreferencesGroup group() {
        if (group == null)
            section(tr("General"));
        return group;
    }

    public void append(Widget widget) {
        var row = new PreferencesRow();
        row.addCssClass("sencentra-settings-custom");
        row.setActivatable(false);
        row.setSelectable(false);
        row.setChild(widget);
        row.setVisible(widget.getVisible());
        widget.onNotify("visible", _ -> row.setVisible(widget.getVisible()));
        group().add(row);
    }

    public ComboRow choice(String title, int selected, String... options) {
        var row = new ComboRow();
        row.setUseMarkup(false);
        row.setTitle(title);
        var model = new StringList();
        for (String option : options)
            model.append(option);
        row.setModel(model);
        row.setSelected(selected);
        group().add(row);
        return row;
    }

    public SwitchRow toggle(String title, boolean active) {
        var row = new SwitchRow();
        row.setUseMarkup(false);
        row.setTitle(title);
        row.setActive(active);
        group().add(row);
        return row;
    }

    public void applySwitch(SwitchRow row, Function<Boolean, Callable<Void>> save) {
        boolean[] confirmed = { row.getActive() };
        row.onNotify("active", _ -> {
            boolean next = row.getActive();
            if (next != confirmed[0])
                panel.run(save.apply(next), _ -> {
                    confirmed[0] = next;
                    changed.run();
                }, () -> row.setActive(confirmed[0]));
        });
    }

    public CheckButton check(String title, boolean active) {
        CheckButton control = new CheckButton();
        control.setChild(label(title));
        control.setActive(active);
        append(control);
        return control;
    }

    public Entry entry(String title, String value, int max) {
        var row = new ActionRow();
        row.setUseMarkup(false);
        row.setTitle(title);
        row.setTitleLines(0);
        Entry field = FormFields.input(value, null, max);
        field.setHexpand(false);
        field.setValign(Align.CENTER);
        row.addSuffix(field);
        row.setActivatableWidget(field);
        group().add(row);
        return field;
    }

    public Button button(String title, Runnable action) {
        return actionButton(title, action, "");
    }

    public Button primary(String title, Runnable action) {
        return actionButton(title, action, "suggested-action");
    }

    public Button destructive(String title, Runnable action) {
        return actionButton(title, action, "destructive-action");
    }

    private Button actionButton(String title, Runnable action, String style) {
        Button button = new Button();
        if (!style.isEmpty())
            button.addCssClass(style);
        button.setChild(label(title));
        button.setHalign(Align.START);
        button.onClicked(() -> {
            if (!panel.closed && !panel.busy)
                action.run();
        });
        append(button);
        return button;
    }

    public void info(String text) {
        Label note = label(text);
        note.addCssClass("dim-label");
        append(note);
    }

    public void confirm(String prompt, String accept, Runnable action) {
        if (panel.closed || panel.busy)
            return;
        GtkWidgets.confirm(panel.window, prompt, accept, () -> {
            if (!panel.closed && !panel.busy)
                action.run();
        });
    }

    public void confirmDestructive(String prompt, String accept, Runnable action) {
        GtkWidgets.confirmDestructive(panel.window, prompt, accept, () -> {
            if (!panel.closed && !panel.busy)
                action.run();
        });
    }

    public void invalid() {
        panel.status.setText(tr("Invalid value. Check units and limits."));
    }

    public void saved(String text) {
        changed.run();
        panel.toast(text);
    }

    public static long quantity(Entry input, long multiplier, long maximum) {
        String text = input.getText().strip();
        if (!text.matches("[0-9]{1,16}(\\.[0-9]{1,24})?"))
            throw new IllegalArgumentException("Invalid number");
        long value = new BigDecimal(text).multiply(BigDecimal.valueOf(multiplier)).longValueExact();
        if (value < 0 || value > maximum)
            throw new IllegalArgumentException("Outside supported range");
        return value;
    }

    public static String units(long bytes, long multiplier) {
        return BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(multiplier)).stripTrailingZeros().toPlainString();
    }

    public static String size(long bytes) {
        return String.format(Locale.ROOT, "%.2f MiB", bytes / (double) MIB);
    }

    @FunctionalInterface
    public interface IdChange {

        void set(String id, boolean enabled) throws Exception;
    }

    public void manageIds(String title, Supplier<Set<String>> source, IdChange change, String add, String remove) {
        subpage(title);
        section(tr("Manage nodes"));
        Entry id = entry(tr("Full Node ID"), "", 128);
        var manageGroup = group;
        section(tr("Nodes"));
        var nodeGroup = group;
        Box content = new Box(Orientation.VERTICAL, 4);
        var list = new ListBox();
        list.setSelectionMode(SelectionMode.NONE);
        list.setShowSeparators(true);
        var empty = label(tr("No nodes"));
        empty.addCssClass("dim-label");
        content.append(empty);
        content.append(list);
        append(content);

        class NodeList {

            final TreeMap<String, ListBoxRow> rows = new TreeMap<>();
            long generation;

            void refresh() {
                long expected = ++generation;
                panel.read(() -> Set.copyOf(source.get()), ids -> {
                    if (generation == expected && panel.currentPage(content))
                        render(ids, expected);
                });
            }

            void render(Set<String> ids, long expected) {
                nodeGroup.setTitle(trn("%d node", "%d nodes", ids.size()).formatted(ids.size()));
                empty.setVisible(ids.isEmpty());
                rows.entrySet().removeIf(entry -> {
                    if (ids.contains(entry.getKey()))
                        return false;
                    list.remove(entry.getValue());
                    return true;
                });
                var missing = ids.stream().filter(peer -> !rows.containsKey(peer)).sorted().toList();
                if (missing.isEmpty())
                    return;
                int[] index = { 0 };
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    if (panel.closed || generation != expected || !panel.currentPage(content))
                        return false;
                    int end = Math.min(missing.size(), index[0] + 30);
                    while (index[0] < end)
                        insert(missing.get(index[0]++));
                    return index[0] < missing.size();
                });
            }

            void insert(String peer) {
                Box row = new Box(Orientation.HORIZONTAL, 8);
                row.setMarginTop(6);
                row.setMarginBottom(6);
                Label node = copyableLabel(peer);
                node.addCssClass("monospace");
                node.setHexpand(true);
                node.setValign(Align.CENTER);
                row.append(node);
                Button removeButton = Button.withLabel(remove);
                removeButton.setValign(Align.CENTER);
                removeButton.onClicked(() -> {
                    if (panel.closed || panel.busy)
                        return;
                    panel.run(() -> {
                        change.set(peer, false);
                        return null;
                    }, _ -> {
                        changed.run();
                        refresh();
                        panel.toast(tr("Node list updated."));
                    });
                });
                row.append(removeButton);
                var item = new ListBoxRow();
                item.setActivatable(false);
                item.setSelectable(false);
                item.setChild(row);
                var following = rows.higherEntry(peer);
                list.insert(item, following == null ? -1 : following.getValue().getIndex());
                rows.put(peer, item);
            }
        }
        var nodes = new NodeList();
        group = manageGroup;
        primary(add, () -> {
            String peer = id.getText().strip().toLowerCase(Locale.ROOT);
            if (!NodeIdentity.isCanonicalId(peer) || peer.equals(runtime.getNodeId())) {
                invalid();
                return;
            }
            panel.run(() -> {
                change.set(peer, true);
                return null;
            }, _ -> {
                id.setText("");
                changed.run();
                nodes.refresh();
                panel.toast(tr("Node list updated."));
            });
        });
        group = nodeGroup;
        nodes.refresh();
    }
}
