package io.github.q7nm.spark.gui.dialogs;
import io.github.q7nm.spark.gui.settings.GtkSettings;
import io.github.q7nm.spark.gui.settings.widgets.SettingsLayout;
import static io.github.q7nm.spark.gui.widgets.GtkWidgets.*;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.peer.DirectoryEntry;
import org.gnome.glib.GLib;
import org.gnome.gtk.*;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class GtkPanels {
    public record Jump(String peer, String label, int offset, String messageId) {}
    private final ApplicationWindow parent;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final Runnable changed;
    private Panel active;

    public GtkPanels(ApplicationWindow parent, NodeRuntime runtime, ExecutorService worker, Runnable changed) {
        this.parent = parent;
        this.runtime = runtime;
        this.worker = worker;
        this.changed = changed;
    }

    public boolean isOpen() { return active != null; }

    private Panel open(String title) {
        return open(title,false);
    }

    private Panel open(String title,boolean settings) {
        return open(title,settings,false);
    }

    private Panel open(String title,boolean settings,boolean compact) {
        if (active != null) { active.window.present(); return null; }
        active = new Panel(title,settings,compact);
        if(!compact)active.window.present();
        return active;
    }

    public final class Panel {
        public final Window window = new Window();
        public final Box body = new Box(Orientation.VERTICAL, 8);
        public final Label status = label("");
        public final Box navigation = new Box(Orientation.VERTICAL, 4);
        public boolean closed, busy, profilePending;
        private boolean backgroundPending;
        Runnable onDismiss=()->{};
        Panel(String title,boolean settings,boolean compact) {
            io.github.q7nm.spark.gui.widgets.FormFields.install(window);
            body.addCssClass("spark-dialog");
            window.setTitle(title);
            window.setTransientFor(parent);
            window.setDestroyWithParent(true);
            window.setModal(true);
            window.setDefaultSize(settings ? 920 : 480, compact ? -1 : settings ? 680 : 560);
            if(compact)window.setResizable(false);
            body.setMarginTop(14);
            body.setMarginBottom(14);
            body.setMarginStart(14);
            body.setMarginEnd(14);
            Box outer = new Box(Orientation.VERTICAL, 6);
            status.setMarginStart(14);
            status.setMarginEnd(14);
            status.setMarginBottom(10);
            status.addCssClass("dim-label");
            status.setVisible(false);
            status.onNotify("label",ignored->status.setVisible(!status.getText().isBlank()));
            if(compact) {
                body.setMarginTop(20);body.setMarginBottom(16);
                body.setMarginStart(20);body.setMarginEnd(20);
                outer.append(body);outer.append(status);
                window.setChild(outer);
            } else {
                var contentScroll=scroll(body);
                outer.append(contentScroll);outer.append(status);
                if(settings)window.setChild(SettingsLayout.create(window,navigation,body,outer,contentScroll));
                else window.setChild(outer);
            }
            window.onCloseRequest(() -> {
                if (busy) return true;
                closed = true;
                if (active == this) active = null;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{onDismiss.run();return false;});
                return false;
            });
            closeOnEscape(window);
        }
        public <T> void run(Callable<T> action, Consumer<T> done) {
            stage(() -> {
                try { return CompletableFuture.completedFuture(action.call()); }
                catch (Exception e) { return CompletableFuture.failedFuture(e); }
            }, done);
        }
        public <T> void stage(Supplier<? extends CompletionStage<T>> action, Consumer<T> done) {
            stage(action,done,() -> {});
        }
        public <T> void stage(Supplier<? extends CompletionStage<T>> action, Consumer<T> done, Runnable cleanup) {
            if (busy || closed) { cleanup.run(); return; }
            busy = true;
            body.setSensitive(false);
            navigation.setSensitive(false);
            status.setText("Working…");
            try {
                worker.execute(() -> {
                    try {
                        Objects.requireNonNull(action.get()).whenComplete((value,error) -> finish(value,error,done));
                    } catch (Exception error) { finishError(); }
                    finally { cleanup.run(); }
                });
            } catch (RuntimeException error) { cleanup.run(); finishError(); }
        }
        private void finishError() {
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (closed) return false;
                busy = false;
                body.setSensitive(true);
                navigation.setSensitive(true);
                status.setText("Operation failed. Check input, availability and permissions.");
                return false;
            });
        }
        private <T> void finish(T value, Throwable error, Consumer<T> done) {
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (closed) return false;
                busy = false;
                body.setSensitive(true);
                navigation.setSensitive(true);
                if (error != null) status.setText("Operation failed. Check input, availability and permissions.");
                else {
                    status.setText("");
                    try { done.accept(value); }
                    catch (RuntimeException e) { status.setText("Could not display result."); }
                }
                return false;
            });
        }
        public <T> void watchValue(Widget anchor,int interval,Callable<T> read,Consumer<T> render,Runnable unavailable) {
            watch(anchor,interval,()->{
                try { return CompletableFuture.completedFuture(read.call()); }
                catch(Exception error) { return CompletableFuture.failedFuture(error); }
            },render,unavailable);
        }
        public <T> void watch(Widget anchor,int interval,Supplier<? extends CompletionStage<T>> read,
                              Consumer<T> render,Runnable unavailable) {
            Runnable poll=()->{
                if(closed||busy||backgroundPending||anchor.getRoot()==null)return;
                backgroundPending=true;
                try {
                    worker.execute(()->{
                        try {
                            Objects.requireNonNull(read.get()).whenComplete((value,error)->
                                    finishBackground(anchor,value,error,render,unavailable));
                        } catch(Exception error) { backgroundFailed(anchor,unavailable); }
                    });
                } catch(RuntimeException error) { backgroundFailed(anchor,unavailable); }
            };
            poll.run();
            GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE,interval,()->{
                if(closed||anchor.getRoot()==null)return false;
                poll.run();
                return true;
            });
        }
        private <T> void finishBackground(Widget anchor,T value,Throwable error,Consumer<T> render,Runnable unavailable) {
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                backgroundPending=false;
                if(!closed&&!busy&&anchor.getRoot()!=null) {
                    if(error!=null||value==null) unavailable.run();
                    else {
                        try { render.accept(value); }
                        catch(RuntimeException failure) { unavailable.run(); }
                    }
                }
                return false;
            });
        }
        private void backgroundFailed(Widget anchor,Runnable unavailable) {
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE,()->{
                backgroundPending=false;
                if(!closed&&!busy&&anchor.getRoot()!=null)unavailable.run();
                return false;
            });
        }
        public void close() { window.close(); }
    }

    public void addContact(Consumer<DirectoryEntry> saved,Runnable dismissed) {
        Panel panel=open("Add contact",false,true);
        if(panel==null)return;
        panel.onDismiss=dismissed;
        new AddContactDialog(panel,runtime,worker,saved).show();
    }

    public void settings() {
        Panel panel = open("Settings",true);
        if (panel != null) new GtkSettings(panel,runtime,changed).show();
    }

    public void profile() {
        Panel panel=open("Your profile",false,true);
        if(panel!=null)new ProfileEditor(panel,runtime,changed).show();
    }

    public void contact(String peer) {
        Panel panel=open("Chat settings");
        if(panel!=null)new ChatSettingsDialog(panel,runtime,worker,peer,changed).show();
    }

    public void forward(ConversationMessage message) {
        Panel panel = open("Forward message");
        if (panel == null) return;
        Label heading=label("Forward message");heading.addCssClass("title-2");panel.body.append(heading);
        Label intro=label("Choose a saved contact. A new encrypted copy will be sent.");
        intro.addCssClass("dim-label");panel.body.append(intro);
        Entry query=io.github.q7nm.spark.gui.widgets.FormFields.input("","Search contacts",256);
        panel.body.append(query);
        Box results=io.github.q7nm.spark.gui.widgets.FormFields.card();
        panel.body.append(results);
        final int[] offset = {0};
        Button previous = Button.withLabel("Previous");
        Button next = Button.withLabel("Next");
        Runnable load = () -> {
            String q = query.getText();
            int page = offset[0];
            panel.run(() -> runtime.getContactService().getContacts(q,51,page), entries -> {
                clear(results);
                previous.setSensitive(page>0);
                next.setSensitive(entries.size()>50);
                if (entries.isEmpty()) results.append(label("No contacts."));
                for (var recipient : entries.subList(0,Math.min(50,entries.size()))) {
                    Button recipientButton=new Button();recipientButton.addCssClass("spark-list-action");
                    Box row=new Box(Orientation.HORIZONTAL,10);
                    row.append(io.github.q7nm.spark.gui.widgets.SparkIcons.create(io.github.q7nm.spark.gui.widgets.SparkIcons.Kind.CONTACTS));
                    Box details=new Box(Orientation.VERTICAL,3);details.setHexpand(true);
                    Label name=label(recipient.label());name.addCssClass("heading");details.append(name);
                    Label id=label(recipient.nodeId().substring(0,12));id.addCssClass("dim-label");details.append(id);
                    row.append(details);row.append(io.github.q7nm.spark.gui.widgets.SparkIcons.create(io.github.q7nm.spark.gui.widgets.SparkIcons.Kind.RIGHT));
                    recipientButton.setChild(row);
                    recipientButton.onClicked(() -> {
                        panel.stage(() -> message.attachment()==null
                                ? runtime.getChatService().forwardText(message.peerId(),message.messageId(),recipient.nodeId())
                                : runtime.getFileOperations().forward(message.peerId(),message.messageId(),recipient.nodeId()).completion(),
                                sentId -> { changed.run(); panel.close(); });
                    });
                    io.github.q7nm.spark.gui.widgets.FormFields.append(results,recipientButton);
                }
            });
        };
        button(panel.body,"Search",() -> { offset[0]=0; load.run(); }).addCssClass("suggested-action");
        query.onActivate(() -> { offset[0]=0; load.run(); });
        Box paging = new Box(Orientation.HORIZONTAL,5);
        previous.addCssClass("flat");next.addCssClass("flat");
        paging.setHalign(Align.CENTER);paging.append(previous);paging.append(next);panel.body.append(paging);
        previous.onClicked(() -> { offset[0]=Math.max(0,offset[0]-50);load.run(); });
        next.onClicked(() -> { offset[0]+=50;load.run(); });
        load.run();
    }

    public static boolean previewable(io.github.q7nm.spark.messaging.model.FileAttachment file) {
        return file != null && file.localCopyAvailable() && (file.outgoing() || file.delivered())
                && file.size()>0 && file.size()<=io.github.q7nm.spark.files.image.ImageCompression.MAX_INPUT_BYTES
                && ("image/png".equals(file.mediaType()) || "image/jpeg".equals(file.mediaType()));
    }

    public void preview(ConversationMessage message,Runnable export) {
        if(!previewable(message.attachment()))return;
        if(active!=null){active.window.present();return;}
        Panel panel=new Panel("Image preview",false,false);
        active=panel;
        new ImageViewer(panel,runtime.getFileOperations(),message,export).show();
    }
}
