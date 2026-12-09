package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.check;
import static io.github.q7nm.sencentra.gui.widgets.GtkWidgets.label;
import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.util.function.Consumer;

import org.gnome.adw.AlertDialog;
import org.gnome.adw.ResponseAppearance;
import org.gnome.gtk.Box;
import org.gnome.gtk.CheckButton;
import org.gnome.gtk.Label;
import org.gnome.gtk.Orientation;
import org.gnome.gtk.Revealer;
import org.gnome.gtk.RevealerTransitionType;
import org.gnome.gtk.Window;

final class DeleteDialog {

    private DeleteDialog() {
    }

    static void show(Window parent, boolean outgoing, boolean activeTransfer, Consumer<Boolean> accepted,
            Runnable cancelled) {
        var dialog = new AlertDialog(tr("Delete message?"),
                activeTransfer ? tr("Deleting an active attachment also cancels its transfer.")
                        : tr("This message will be removed from your device."));
        dialog.addResponse("cancel", tr("Cancel"));
        dialog.addResponse("delete", tr("Delete"));
        dialog.setResponseAppearance("delete", ResponseAppearance.DESTRUCTIVE);
        dialog.setDefaultResponse("cancel");
        dialog.setCloseResponse("cancel");

        Box options = new Box(Orientation.VERTICAL, 8);
        CheckButton everyone = check(options, tr("Delete for everyone"), false);
        if (outgoing) {
            Label note = label(tr("The other device will remove the message when it receives the deletion request."));
            note.addCssClass("dim-label");
            note.addCssClass("caption");
            Revealer detail = new Revealer();
            detail.setChild(note);
            detail.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
            options.append(detail);
            everyone.onToggled(() -> detail.setRevealChild(everyone.getActive()));
            dialog.setExtraChild(options);
        }

        dialog.choose(parent, null, result -> {
            String response;
            try {
                response = dialog.chooseFinish(result);
            } catch (Exception error) {
                cancelled.run();
                return;
            }
            if ("delete".equals(response))
                accepted.accept(outgoing && everyone.getActive());
            else
                cancelled.run();
        });
    }
}
