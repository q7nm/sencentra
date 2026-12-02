package io.github.q7nm.spark.gui.chat;

import io.github.q7nm.spark.gui.widgets.FormFields;
import io.github.q7nm.spark.gui.widgets.GtkMotion;
import io.github.q7nm.spark.gui.widgets.GtkWidgets;
import org.gnome.gtk.*;
import java.util.function.Consumer;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

final class DeleteDialog {
    private DeleteDialog(){}

    static void show(Window parent,boolean outgoing,boolean activeTransfer,Consumer<Boolean> accepted,Runnable cancelled){
        Window dialog=new Window();
        dialog.setTitle("Delete message");
        dialog.setTransientFor(parent);dialog.setModal(true);
        dialog.setDestroyWithParent(true);dialog.setResizable(false);
        dialog.setDefaultSize(400,-1);
        FormFields.install(dialog);
        Box body=new Box(Orientation.VERTICAL,14);
        body.addCssClass("spark-dialog");
        body.setMarginStart(20);body.setMarginEnd(20);body.setMarginTop(20);body.setMarginBottom(20);
        Label heading=label("Delete message?");heading.addCssClass("title-2");
        body.append(heading);
        body.append(label(activeTransfer?"Deleting an active attachment also cancels its transfer.":"This message will be removed from your device."));
        CheckButton everyone=check(body,"Delete for everyone",false);
        everyone.setVisible(outgoing);
        Label note=label("The other device will remove the message when it receives the deletion request.");
        note.addCssClass("dim-label");note.addCssClass("caption");
        Revealer detail=new Revealer();
        detail.setChild(note);detail.setTransitionType(RevealerTransitionType.SLIDE_DOWN);
        detail.setTransitionDuration(GtkMotion.SHORT);body.append(detail);
        everyone.onToggled(()->detail.setRevealChild(outgoing&&everyone.getActive()));
        Box buttons=new Box(Orientation.HORIZONTAL,8);buttons.setHalign(Align.END);
        boolean[] confirmed={false},finished={false};
        Button cancel=button(buttons,"Cancel",dialog::close);cancel.addCssClass("flat");
        Button delete=button(buttons,"Delete",()->{
            if(finished[0])return;
            boolean remote=outgoing&&everyone.getActive();
            confirmed[0]=true;
            dialog.close();
            accepted.accept(remote);
        });
        delete.addCssClass("destructive-action");
        body.append(buttons);dialog.setChild(body);dialog.setDefaultWidget(cancel);
        GtkWidgets.closeOnEscape(dialog);
        dialog.onCloseRequest(()->{
            if(!finished[0]){
                finished[0]=true;
                if(!confirmed[0])cancelled.run();
            }
            return false;
        });
        dialog.present();GtkMotion.fadeIn(body,GtkMotion.SHORT);cancel.grabFocus();
    }
}
