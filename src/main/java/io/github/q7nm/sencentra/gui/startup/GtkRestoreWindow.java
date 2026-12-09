package io.github.q7nm.sencentra.gui.startup;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.button;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.clear;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.closeOnEscape;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.configureVerticalScroll;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.confirm;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.copyableLabel;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import org.gnome.adw.HeaderBar;
import org.gnome.adw.StatusPage;
import org.gnome.adw.ToolbarView;
import org.gnome.adw.Window;
import org.gnome.glib.GLib;
import org.gnome.gtk.Align;
import org.gnome.gtk.ApplicationWindow;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.CheckButton;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PasswordEntry;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.Stack;
import org.gnome.gtk.StackTransitionType;

import io.github.q7nm.sencentra.backup.BackupRestore;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.GtkFileChoice;
import io.github.q7nm.sencentra.gui.widgets.SencentraIcons;

public final class GtkRestoreWindow {

    private final ApplicationWindow parent;
    private final ExecutorService worker;
    private final GtkApplication.Restore restore;
    private final Runnable finished;
    private final Window window = new Window();
    private final Stack pages = new Stack();
    private final Box body = new Box(Orientation.VERTICAL, 8);
    private final Label status = label("");
    private Path archive, recovery;
    private boolean busy, closed, restored;

    public GtkRestoreWindow(ApplicationWindow parent, ExecutorService worker, GtkApplication.Restore restore,
            Runnable finished) {
        this.parent = parent;
        this.worker = worker;
        this.restore = restore;
        this.finished = finished;
    }

    public void show() {
        StartupStyle.install(window);

        window.setTitle(tr("Restore encrypted backup"));
        window.setTransientFor(parent);
        window.setModal(true);
        window.setDestroyWithParent(true);
        if (parent.getWidth() < 440)
            window.setDefaultSize(parent.getWidth(), Math.min(600, parent.getHeight()));
        else
            window.setDefaultSize(480, 600);
        body.setSpacing(12);
        body.setMarginTop(18);
        body.setMarginBottom(18);
        body.setMarginStart(28);
        body.setMarginEnd(28);
        var scroll = new ScrolledWindow();
        configureVerticalScroll(scroll);
        scroll.setVexpand(true);
        scroll.setChild(body);
        Box outer = new Box(Orientation.VERTICAL, 6);
        outer.append(scroll);
        outer.append(status);
        status.setMarginStart(14);
        status.setMarginEnd(14);
        status.setMarginBottom(10);
        status.setVisible(false);
        status.onNotify("label", _ -> status.setVisible(!status.getText().isBlank()));
        pages.setTransitionType(StackTransitionType.CROSSFADE);
        pages.setHhomogeneous(false);
        pages.setVhomogeneous(false);
        pages.onNotify("transition-running", _ -> discardRestorePage());
        pages.addNamed(outer, "restore");
        var toolbar = new ToolbarView();
        toolbar.addTopBar(new HeaderBar());
        toolbar.setContent(pages);
        window.setContent(toolbar);
        window.onCloseRequest(() -> {
            if (busy)
                return true;
            window.setFocus(null);
            if (!closed) {
                closed = true;
                finished.run();
            }
            return false;
        });
        Box header = new Box(Orientation.VERTICAL, 8);
        header.setHalign(Align.CENTER);
        Box emblem = new Box(Orientation.VERTICAL, 0);
        emblem.addCssClass("sencentra-startup-emblem");
        emblem.setSizeRequest(64, 64);
        emblem.setHalign(Align.CENTER);
        var icon = SencentraIcons.create(SencentraIcons.Kind.BACKUP, 34);
        icon.setHalign(Align.CENTER);
        icon.setValign(Align.CENTER);
        icon.setVexpand(true);
        emblem.append(icon);
        header.append(emblem);
        Label title = label(tr("Restore your profile"));
        title.addCssClass("title-2");
        header.append(title);
        body.append(header);
        Label intro = label(
                tr("Restore before unlocking. An existing profile is moved aside, not merged. Never operate two copies of the same identity at once."));
        intro.addCssClass("dim-label");
        body.append(intro);
        Label archiveHeading = label(tr("Backup archive"));
        archiveHeading.addCssClass("heading");
        body.append(archiveHeading);
        Box archiveCard = FormFields.card(), archiveRow = new Box(Orientation.VERTICAL, 8);
        Label archiveLabel = label(tr("No backup selected"));
        archiveLabel.addCssClass("dim-label");
        archiveRow.append(archiveLabel);
        button(archiveRow, tr("Choose backup…"), () -> choose(tr("Choose encrypted backup"), path -> {
            archive = path;
            archiveLabel.setText(path.toString());
        }));
        FormFields.append(archiveCard, archiveRow);
        body.append(archiveCard);
        Label authHeading = label(tr("Unlock backup"));
        authHeading.addCssClass("heading");
        body.append(authHeading);
        Box authentication = FormFields.card();
        body.append(authentication);
        CheckButton useRecovery = new CheckButton();
        useRecovery.setChild(label(tr("Restore using the separate recovery key file instead of the backup password")));
        FormFields.append(authentication, useRecovery);
        Box passwordBox = new Box(Orientation.VERTICAL, 5);
        passwordBox.append(label(tr("Password used when backup was created")));
        PasswordEntry password = new PasswordEntry();
        password.setWidthChars(12);
        passwordBox.append(password);
        Stack authenticationPages = new Stack();
        authenticationPages.setVhomogeneous(false);
        authenticationPages.setInterpolateSize(true);
        authenticationPages.setTransitionType(StackTransitionType.CROSSFADE);
        authenticationPages.addNamed(passwordBox, "password");
        Box recoveryBox = new Box(Orientation.VERTICAL, 5);
        Label keyLabel = label(tr("No recovery key selected"));
        recoveryBox.append(keyLabel);
        button(recoveryBox, tr("Choose recovery key…"), () -> choose(tr("Choose private recovery key"), path -> {
            recovery = path;
            keyLabel.setText(path.toString());
        }));
        recoveryBox.append(label(tr("New master password")));
        PasswordEntry newPassword = new PasswordEntry();
        newPassword.setWidthChars(12);
        recoveryBox.append(newPassword);
        recoveryBox.append(label(tr("Repeat new master password")));
        PasswordEntry repeat = new PasswordEntry();
        repeat.setWidthChars(12);
        recoveryBox.append(repeat);
        authenticationPages.addNamed(recoveryBox, "recovery");
        authenticationPages.setVisibleChildName("password");
        FormFields.append(authentication, authenticationPages);
        useRecovery.onToggled(() -> {
            boolean active = useRecovery.getActive();
            var focus = window.getFocus();
            if (focus != null && focus.isAncestor(authenticationPages))
                window.setFocus(useRecovery);
            authenticationPages.setVisibleChildName(active ? "recovery" : "password");
            password.setText("");
            newPassword.setText("");
            repeat.setText("");
        });
        CheckButton replace = new CheckButton();
        replace.setChild(label(tr("Allow replacing an existing profile (retained separately)")));
        Box options = FormFields.card();
        FormFields.append(options, replace);
        body.append(options);
        Box actions = new Box(Orientation.HORIZONTAL, 8);
        actions.setHalign(Align.END);
        Button cancel = button(actions, tr("Cancel"), window::close);
        cancel.addCssClass("flat");
        Button restoreButton = button(actions, tr("Restore"), () -> {
            if (busy || restored)
                return;
            boolean recover = useRecovery.getActive(), replaceExisting = replace.getActive();
            if (archive == null || recover && recovery == null) {
                status.setText(tr("Select the required archive and recovery key."));
                return;
            }
            confirm(window, replaceExisting
                    ? tr("Restore the backup and retain the existing profile separately? Never operate both copies of the same identity.")
                    : tr("Restore the selected encrypted backup? An existing profile will not be replaced."), tr("Restore"),
                    () -> {
                        if (busy || closed || restored)
                            return;
                        char[] secret = recover ? null : password.getText().toCharArray();
                        char[] next = recover ? newPassword.getText().toCharArray() : null;
                        char[] repeated = recover ? repeat.getText().toCharArray() : null;
                        password.setText("");
                        newPassword.setText("");
                        repeat.setText("");
                        if (recover && (next == null || next.length < 8 || !Arrays.equals(next, repeated))) {
                            wipe(next);
                            wipe(repeated);
                            status.setText(tr("New passwords must match and have at least 8 characters."));
                            return;
                        }
                        wipe(repeated);
                        Path file = archive, key = recover ? recovery : null;
                        busy = true;
                        suspendForm();
                        status.setText(tr("Verifying and restoring backup…"));
                        try {
                            worker.execute(() -> {
                                BackupRestore.Result result = null;
                                try {
                                    result = restore.restore(file, secret, key, next, replaceExisting);
                                } catch (Exception _) {
                                } finally {
                                    wipe(secret);
                                    wipe(next);
                                }
                                var restoredProfile = result;
                                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                                    busy = false;
                                    if (restoredProfile == null) {
                                        body.setSensitive(true);
                                        status.setText(
                                                tr("Restore failed. Check credentials, archive, disk space and whether a previous profile is already retained."));
                                    } else {
                                        restored = true;
                                        showResult(restoredProfile.previousProfile());
                                    }
                                    return false;
                                });
                            });
                        } catch (RuntimeException error) {
                            wipe(secret);
                            wipe(next);
                            busy = false;
                            body.setSensitive(true);
                            status.setText(tr("Could not start restore."));
                        }
                    });
        });
        restoreButton.addCssClass("suggested-action");
        body.append(actions);
        closeOnEscape(window);
        window.present();
    }

    private void showResult(Path previousProfile) {
        StatusPage page = new StatusPage();
        page.setIconName("emblem-ok-symbolic");
        page.setTitle(tr("Restore complete"));
        page.setDescription(tr("Profile restored. Unlock it using the backup password or the new password."));

        Box details = new Box(Orientation.VERTICAL, 18);
        if (previousProfile != null) {
            Box retained = new Box(Orientation.VERTICAL, 6);
            retained.addCssClass("card");
            Label heading = label(tr("Previous profile retained at:"));
            heading.addCssClass("heading");
            Label path = copyableLabel(previousProfile.toString());
            path.addCssClass("dim-label");
            path.setXalign(0);
            Box content = new Box(Orientation.VERTICAL, 6);
            content.setMarginTop(12);
            content.setMarginBottom(12);
            content.setMarginStart(16);
            content.setMarginEnd(16);
            content.append(heading);
            content.append(path);
            retained.append(content);
            details.append(retained);
        }
        Button unlock = new Button();
        unlock.setLabel(tr("Return to unlock"));
        unlock.addCssClass("suggested-action");
        unlock.setHalign(Align.CENTER);
        unlock.onClicked(window::close);
        details.append(unlock);
        page.setChild(details);

        status.setText("");
        pages.addNamed(page, "result");
        pages.setVisibleChildName("result");
        window.setDefaultWidget(unlock);
        unlock.grabFocus();
        discardRestorePage();
    }

    private void discardRestorePage() {
        if (!restored || pages.getTransitionRunning())
            return;
        GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
            if (!closed && !pages.getTransitionRunning()) {
                var form = pages.getChildByName("restore");
                if (form != null) {
                    clear(body);
                    pages.remove(form);
                }
            }
            return false;
        });
    }

    private void choose(String title, Consumer<Path> done) {
        if (busy)
            return;
        busy = true;
        suspendForm();
        try {
            GtkFileChoice.choose(window, title, GtkFileChoice.Mode.OPEN, null, path -> {
                busy = false;
                body.setSensitive(true);
                if (!closed && path != null)
                    done.accept(path);
            });
        } catch (RuntimeException error) {
            busy = false;
            body.setSensitive(true);
            status.setText(tr("Could not open chooser."));
        }
    }

    private void suspendForm() {
        var focus = window.getFocus();
        if (focus != null && focus.isAncestor(body))
            window.setFocus(null);
        body.setSensitive(false);
    }

    private static void wipe(char[] value) {
        if (value != null)
            Arrays.fill(value, '\0');
    }
}
