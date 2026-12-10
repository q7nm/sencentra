package io.github.q7nm.sencentra.gui.dialogs;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.confirmDestructive;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.scroll;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.text;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Objects;

import org.gnome.gtk.Align;
import org.gnome.gtk.Box;
import org.gnome.gtk.Button;
import org.gnome.gtk.CheckButton;
import org.gnome.gtk.Entry;
import org.gnome.gtk.FileDialog;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.PolicyType;
import org.gnome.gtk.ScrolledWindow;
import org.gnome.gtk.TextView;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.app.profile.ProfileDetails;
import io.github.q7nm.sencentra.gui.widgets.AvatarImages;
import io.github.q7nm.sencentra.gui.widgets.AvatarView;
import io.github.q7nm.sencentra.gui.widgets.FormFields;
import io.github.q7nm.sencentra.gui.widgets.UiUpdates;

final class ProfileEditor {

    private record Self(String name, ProfileDetails details, byte[] image) {
    }

    private final GtkPanels.Panel panel;
    private final NodeRuntime runtime;
    private final Runnable changed;
    private final AvatarView avatar = new AvatarView(64);
    private final Button remove = Button.withLabel(tr("Remove photo"));
    private Self current;

    ProfileEditor(GtkPanels.Panel panel, NodeRuntime runtime, Runnable changed) {
        this.panel = panel;
        this.runtime = runtime;
        this.changed = changed;
    }

    void show() {
        panel.nativeDialog().setContentWidth(460);
        panel.nativeDialog().setContentHeight(620);
        panel.body.setMarginStart(0);
        panel.body.setMarginEnd(0);
        panel.body.setMarginTop(0);
        panel.body.setMarginBottom(0);
        panel.body.setVexpand(true);
        panel.present();
        panel.read(this::read, self -> {
            current = Objects.requireNonNull(self);
            build();
        });
    }

    private Self read() throws Exception {
        String name = runtime.getProfileName();
        var details = runtime.getProfileService().get();
        return new Self(name, details, AvatarImages.render(details.avatar(), name, runtime.getNodeId(), 128));
    }

    private void build() {
        Self self = Objects.requireNonNull(current);
        Box form = new Box(Orientation.VERTICAL, 12);
        form.setMarginStart(16);
        form.setMarginEnd(16);
        form.setMarginTop(14);
        form.setMarginBottom(12);
        Box header = new Box(Orientation.HORIZONTAL, 12);
        header.append(avatar.widget());
        avatar.setImage(self.image());
        Box heading = new Box(Orientation.VERTICAL, 5);
        heading.setHexpand(true);
        heading.setValign(Align.CENTER);
        Label title = label(tr("Your profile"));
        title.addCssClass("title-2");
        heading.append(title);
        Box photoActions = new Box(Orientation.HORIZONTAL, 6);
        Button choose = Button.withLabel(tr("Change photo"));
        choose.addCssClass("flat");
        remove.addCssClass("flat");
        remove.addCssClass("destructive-action");
        photoActions.setHalign(Align.START);
        photoActions.append(choose);
        photoActions.append(remove);
        Label photoNote = label(tr("Photo changes are saved immediately."));
        photoNote.addCssClass("dim-label");
        photoNote.addCssClass("caption");
        heading.append(photoNote);
        header.append(heading);
        form.append(header);
        form.append(photoActions);
        choose.onClicked(this::choosePhoto);
        remove.onClicked(() -> {
            if (panel.busy || panel.closed)
                return;
            confirmDestructive(panel.window, tr("Remove your profile photo?"), tr("Remove photo"), () -> {
                if (panel.busy || panel.closed)
                    return;
                panel.run(() -> {
                    runtime.getProfileService().clearAvatar();
                    return read();
                }, saved -> accept(saved, tr("Photo removed.")));
            });
        });
        UiUpdates.sensitive(remove, self.details().hasAvatar());

        section(form, tr("Personal information"));
        Box personal = FormFields.card();
        Entry name = FormFields.entry(personal, tr("Display name"), self.name(), tr("Your name"), 64);
        Entry status = FormFields.entry(personal, tr("Status"), self.details().status(), tr("Optional status"), 80);
        Label count = label("");
        count.setHalign(Align.END);
        count.addCssClass("dim-label");
        TextView about = FormFields.multiline(personal, tr("About"), self.details().description(), 84, count);
        Runnable updateCount = () -> {
            String value = text(about);
            int length = value.codePointCount(0, value.length());
            UiUpdates.text(count, length + " / 500");
            UiUpdates.css(count, "error", length > 500);
        };
        about.getBuffer().onChanged(updateCount::run);
        updateCount.run();
        form.append(personal);

        section(form, tr("Privacy"));
        Box privacy = FormFields.card();
        Box access = new Box(Orientation.VERTICAL, 5);
        Label caption = label(tr("Who can see your photo, status and about"));
        caption.addCssClass("dim-label");
        access.append(caption);
        Box visibility = new Box(Orientation.VERTICAL, 0);
        int selectedVisibility = switch (self.details().visibility()) {
            case LOCAL -> 0;
            case CONTACTS -> 1;
            case PUBLIC -> 2;
        };
        CheckButton[] choices = FormFields.radioChoices(visibility, Orientation.HORIZONTAL, selectedVisibility,
                tr("Only me"), tr("My contacts"), tr("Everyone"));
        CheckButton onlyMe = choices[0], contacts = choices[1], everyone = choices[2];
        access.append(visibility);
        Label explanation = label(tr("Your display name is shared separately with the network."));
        explanation.addCssClass("dim-label");
        access.append(explanation);
        FormFields.append(privacy, access);
        form.append(privacy);

        section(form, tr("Identity"));
        Box identity = FormFields.card();
        FormFields.append(identity, ProfileIdentityView.nodeIdRow(runtime.getNodeId()));
        form.append(identity);

        ScrolledWindow scroll = scroll(form);
        scroll.setHexpand(true);
        scroll.setHalign(Align.FILL);
        scroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        scroll.setPropagateNaturalHeight(false);
        scroll.setPropagateNaturalWidth(false);
        panel.body.append(scroll);

        Box actions = new Box(Orientation.HORIZONTAL, 8);
        actions.setHalign(Align.END);
        Button close = Button.withLabel(tr("Close"));
        close.addCssClass("flat");
        close.onClicked(panel::close);
        Button save = Button.withLabel(tr("Save changes"));
        save.addCssClass("suggested-action");
        actions.append(close);
        actions.append(save);
        form.append(actions);
        Runnable submit = () -> {
            if (panel.busy || panel.closed)
                return;
            String newName = name.getText().strip(), newStatus = status.getText(), newAbout = text(about);
            ProfileDetails.Visibility selected;
            if (onlyMe.getActive())
                selected = ProfileDetails.Visibility.LOCAL;
            else if (contacts.getActive())
                selected = ProfileDetails.Visibility.CONTACTS;
            else if (everyone.getActive())
                selected = ProfileDetails.Visibility.PUBLIC;
            else
                return;
            Self before = Objects.requireNonNull(current);
            ProfileDetails desired;
            try {
                if (newName.chars().anyMatch(Character::isISOControl))
                    throw new IllegalArgumentException();
                desired = new ProfileDetails(newAbout, newStatus, null, selected, 0);
            } catch (IllegalArgumentException error) {
                panel.status.setText(tr("Check the profile text and character limits."));
                return;
            }
            panel.run(() -> {
                var previous = before.details();
                if (!Objects.equals(previous.description(), desired.description())
                        || !Objects.equals(previous.status(), desired.status())
                        || previous.visibility() != desired.visibility())
                    runtime.getProfileService().updateText(desired.description(), desired.status(),
                            desired.visibility());
                if (!Objects.equals(before.name(), newName.isEmpty() ? null : newName))
                    runtime.setProfileName(newName);
                return null;
            }, saved -> {
                changed.run();
                panel.close();
            });
        };
        save.onClicked(submit::run);
        name.onActivate(submit::run);
        status.onActivate(submit::run);
        panel.nativeDialog().setDefaultWidget(save);
        name.grabFocus();
    }

    private static void section(Box form, String value) {
        Label heading = label(value);
        heading.addCssClass("heading");
        form.append(heading);
    }

    private void accept(Self saved, String message) {
        current = Objects.requireNonNull(saved);
        avatar.setImage(saved.image());
        UiUpdates.sensitive(remove, saved.details().hasAvatar());
        changed.run();
        panel.status.setText(message);
    }

    private record AvatarImport(Self saved, String error) {
    }

    private void choosePhoto() {
        if (panel.busy || panel.closed)
            return;
        FileDialog dialog = new FileDialog();
        dialog.setTitle(tr("Choose PNG, JPEG or SVG"));
        dialog.setModal(true);
        panel.setBusy(true);
        panel.body.setSensitive(false);
        dialog.open(panel.window, null, result -> {
            Path selected = null;
            try {
                var file = dialog.openFinish(result);
                if (file != null) {
                    URI uri = URI.create(file.getUri());
                    if ("file".equalsIgnoreCase(uri.getScheme()))
                        selected = Path.of(uri);
                }
            } catch (Exception _) {
            }
            panel.setBusy(false);
            panel.body.setSensitive(true);
            if (selected == null || panel.closed)
                return;
            Path path = selected;
            panel.run(() -> {
                try {
                    runtime.getProfileService().importAvatar(path);
                } catch (IOException error) {
                    return new AvatarImport(null, error.getMessage());
                }
                return new AvatarImport(read(), null);
            }, resultValue -> {
                if (resultValue.saved() != null)
                    accept(resultValue.saved(), tr("Photo saved."));
                else
                    panel.status.setText(resultValue.error() == null ? tr("Could not import image.") : resultValue.error());
            });
        });
    }
}
