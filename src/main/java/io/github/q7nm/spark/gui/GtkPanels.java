package io.github.q7nm.spark.gui;

import io.github.q7nm.spark.app.NodeRuntime;
import io.github.q7nm.spark.app.profile.ProfileDetails;
import io.github.q7nm.spark.messaging.model.ConversationMessage;
import io.github.q7nm.spark.messaging.model.HistorySearchPage;
import io.github.q7nm.spark.peer.DirectoryEntry;
import io.github.q7nm.spark.storage.messaging.MessageStorage.ConversationState;
import org.gnome.gdk.Texture;
import org.gnome.glib.GLib;
import org.gnome.gtk.*;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.nio.file.Path;
import java.net.URI;
import java.lang.foreign.Arena;
import java.time.Instant;

final class GtkPanels {
    record Jump(String peer, String label, int offset, String messageId) {}
    private record Self(String name, ProfileDetails details) {}
    private record ContactView(DirectoryEntry entry, ProfileDetails profile, boolean blocked, ConversationState state) {}
    private final ApplicationWindow parent;
    private final NodeRuntime runtime;
    private final ExecutorService worker;
    private final Runnable changed;
    private Panel active;

    GtkPanels(ApplicationWindow parent, NodeRuntime runtime, ExecutorService worker, Runnable changed) {
        this.parent = parent;
        this.runtime = runtime;
        this.worker = worker;
        this.changed = changed;
    }

    boolean isOpen() { return active != null; }

    private Panel open(String title) {
        if (active != null) { active.window.present(); return null; }
        active = new Panel(title);
        return active;
    }

    final class Panel {
        final Window window = new Window();
        final Box body = new Box(Orientation.VERTICAL, 8);
        final Label status = label("");
        boolean closed, busy, profilePending;
        Panel(String title) {
            window.setTitle(title);
            window.setTransientFor(parent);
            window.setDestroyWithParent(true);
            window.setModal(true);
            window.setDefaultSize(480, 560);
            body.setMarginTop(14);
            body.setMarginBottom(14);
            body.setMarginStart(14);
            body.setMarginEnd(14);
            Box outer = new Box(Orientation.VERTICAL, 6);
            outer.append(scroll(body));
            status.setMarginStart(14);
            status.setMarginEnd(14);
            status.setMarginBottom(10);
            outer.append(status);
            window.setChild(outer);
            window.onCloseRequest(() -> {
                if (busy) return true;
                closed = true;
                if (active == this) active = null;
                return false;
            });
            window.present();
        }
        <T> void run(Callable<T> action, Consumer<T> done) {
            stage(() -> {
                try { return CompletableFuture.completedFuture(action.call()); }
                catch (Exception e) { return CompletableFuture.failedFuture(e); }
            }, done);
        }
        <T> void stage(Supplier<? extends CompletionStage<T>> action, Consumer<T> done) {
            stage(action,done,() -> {});
        }
        <T> void stage(Supplier<? extends CompletionStage<T>> action, Consumer<T> done, Runnable cleanup) {
            if (busy || closed) { cleanup.run(); return; }
            busy = true;
            body.setSensitive(false);
            status.setText("Working…");
            try {
                worker.execute(() -> {
                    try {
                        action.get().whenComplete((value,error) -> finish(value,error,done));
                    } catch (Exception error) { finish(null,error,done); }
                    finally { cleanup.run(); }
                });
            } catch (RuntimeException error) { cleanup.run(); finish(null,error,done); }
        }
        private <T> void finish(T value, Throwable error, Consumer<T> done) {
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (closed) return false;
                busy = false;
                body.setSensitive(true);
                if (error != null) status.setText("Operation failed. Check input, availability and permissions.");
                else {
                    status.setText("");
                    try { done.accept(value); }
                    catch (RuntimeException e) { status.setText("Could not display result."); }
                }
                return false;
            });
        }
        void close() { window.close(); }
    }

    static Label label(String text) {
        Label label = new Label(text == null ? "" : text);
        label.setHalign(Align.START);
        label.setWrap(true);
        label.setMaxWidthChars(58);
        return label;
    }

    static Label copyableLabel(String text) {
        Label label = label(text);
        label.setSelectable(true);
        return label;
    }

    private static ScrolledWindow scroll(Box child) {
        var scroll = new ScrolledWindow();
        scroll.setPolicy(PolicyType.NEVER, PolicyType.AUTOMATIC);
        scroll.setOverlayScrolling(false);
        scroll.setVexpand(true);
        scroll.setChild(child);
        return scroll;
    }

    static void clear(Box box) {
        while (box.getFirstChild() != null) box.remove(box.getFirstChild());
    }

    static Button button(Box box, String text, Runnable action) {
        var button = Button.withLabel(text);
        button.onClicked(action::run);
        box.append(button);
        return button;
    }

    static Entry entry(Box box, String title, String value, int max) {
        box.append(label(title));
        Entry entry = new Entry();
        entry.setMaxLength(max);
        entry.setText(value == null ? "" : value);
        box.append(entry);
        return entry;
    }

    private static String text(TextView view) {
        try (Arena arena = Arena.ofConfined()) {
            var start = new TextIter(arena);
            var end = new TextIter(arena);
            view.getBuffer().getStartIter(start);
            view.getBuffer().getEndIter(end);
            return view.getBuffer().getText(start,end,true);
        }
    }

    private static void image(Picture picture, byte[] bytes) {
        try { picture.setPaintable(bytes == null ? null : Texture.fromBytes(bytes)); }
        catch (Exception e) { picture.setPaintable(null); }
        finally { if (bytes != null) Arrays.fill(bytes,(byte)0); }
    }

    void settings() {
        Panel panel = open("Settings");
        if (panel != null) new GtkSettings(panel,runtime,changed).show();
    }

    void profile() {
        Panel panel = open("Your profile");
        if (panel == null) return;
        panel.run(() -> new Self(runtime.getProfileName(), runtime.getProfileService().get()), self -> {
            var details = self.details();
            Entry name = entry(panel.body,"Display name",self.name(),64);
            button(panel.body,"Save name",() -> {
                String value = name.getText();
                panel.run(() -> { runtime.setProfileName(value); return null; }, ignored -> {
                    changed.run(); panel.status.setText("Name saved.");
                });
            });
            Entry status = entry(panel.body,"Status",details.status(),80);
            panel.body.append(label("About (up to 500 characters)"));
            TextView about = new TextView();
            about.setWrapMode(WrapMode.WORD_CHAR);
            about.setSizeRequest(-1,100);
            about.getBuffer().setText(details.description() == null ? "" : details.description(),-1);
            panel.body.append(about);
            panel.body.append(label("Profile details visibility (display name is announced separately)"));
            ComboBoxText visibility = new ComboBoxText();
            for (var value : ProfileDetails.Visibility.values()) visibility.appendText(value.name());
            visibility.setActive(details.visibility().ordinal());
            panel.body.append(visibility);
            button(panel.body,"Save details",() -> {
                String description = text(about), state = status.getText();
                int index = visibility.getActive();
                if (index < 0 || index >= ProfileDetails.Visibility.values().length) return;
                var access = ProfileDetails.Visibility.values()[index];
                panel.run(() -> runtime.getProfileService().updateText(description,state,access), saved -> {
                    changed.run(); panel.status.setText("Details saved.");
                });
            });
            Picture avatar = new Picture();
            avatar.setSizeRequest(120,120);
            avatar.setHalign(Align.START);
            image(avatar,details.avatar());
            panel.body.append(avatar);
            button(panel.body,"Choose avatar…",() -> {
                if (panel.busy || panel.closed) return;
                FileDialog dialog = new FileDialog();
                dialog.setTitle("Choose PNG or JPEG");
                dialog.setModal(true);
                panel.busy = true;
                panel.body.setSensitive(false);
                dialog.open(panel.window,null,result -> {
                    Path selected = null;
                    try {
                        var file = dialog.openFinish(result);
                        if (file != null) {
                            URI uri = URI.create(file.getUri());
                            if ("file".equalsIgnoreCase(uri.getScheme())) selected = Path.of(uri);
                        }
                    } catch (Exception ignored) {}
                    panel.busy = false;
                    panel.body.setSensitive(true);
                    if (selected == null || panel.closed) return;
                    Path path = selected;
                    panel.run(() -> runtime.getProfileService().importAvatar(path), saved -> {
                        image(avatar,saved.avatar()); changed.run(); panel.status.setText("Avatar saved.");
                    });
                });
            });
            button(panel.body,"Remove avatar",() -> panel.run(() -> runtime.getProfileService().clearAvatar(), saved -> {
                image(avatar,saved.avatar()); changed.run(); panel.status.setText("Avatar removed.");
            }));
            panel.body.append(label("Node ID"));
            panel.body.append(copyableLabel(runtime.getNodeId()));
        });
    }

    void contact(String peer) {
        Panel panel = open("Contact and conversation");
        if (panel == null) return;
        panel.run(() -> new ContactView(runtime.getContactService().getEntry(peer),
                runtime.getCachedPeerProfile(peer).orElse(null), runtime.getBlockedPeers().contains(peer),
                runtime.getChatService().conversationState(peer)), view -> {
            DirectoryEntry entry = view.entry();
            panel.body.append(label(entry.label()));
            panel.body.append(copyableLabel(peer));
            panel.body.append(label(entry.directlyConnected() ? "Directly connected" : "Not directly connected"));
            Box remote = new Box(Orientation.VERTICAL,4);
            panel.body.append(remote);
            final ProfileDetails[] shown = {view.profile()};
            showRemote(remote,shown[0]);
            button(panel.body,"Refresh profile",() -> refreshRemoteProfile(panel,remote,peer,shown));
            if (!view.blocked()) refreshRemoteProfile(panel,remote,peer,shown);
            GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 3000, () -> {
                if (panel.closed) return false;
                var cached = runtime.getCachedPeerProfile(peer).orElse(null);
                if (cached != shown[0]) {
                    shown[0] = cached;
                    showRemote(remote,cached);
                }
                return true;
            });
            Entry nickname = entry(panel.body,"Local nickname",entry.nickname(),64);
            Entry host = entry(panel.body,"Manual address (empty clears)",entry.manualHost(),255);
            Entry port = entry(panel.body,"Peer TCP port",entry.manualPort() == null ? "" : entry.manualPort().toString(),5);
            button(panel.body,entry.contact() ? "Save contact" : "Add contact",() -> {
                String n = nickname.getText(), h = host.getText().strip(), p = port.getText().strip();
                Integer number;
                try {
                    number = h.isEmpty() ? null : p.isEmpty() ? io.github.q7nm.spark.config.NetworkLimits.DEFAULT_PORT : Integer.valueOf(p);
                    if (h.isEmpty() && !p.isEmpty() || number != null && (number < 1 || number > 65535)
                            || h.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c)))
                        throw new IllegalArgumentException();
                } catch (IllegalArgumentException e) { panel.status.setText("Invalid address or port."); return; }
                panel.run(() -> {
                    var service = runtime.getContactService();
                    if (service.getEntry(peer).contact()) service.renameContact(peer,n);
                    else service.addContact(peer,n);
                    service.setManualAddress(peer,h.isEmpty() ? null : h,number);
                    if (!runtime.getBlockedPeers().contains(peer)) {
                        try { service.resolveContact(peer); } catch (RuntimeException ignored) {}
                    }
                    return null;
                }, ignored -> { changed.run(); panel.close(); });
            });
            if (entry.contact()) button(panel.body,"Remove contact…",() -> confirm(panel,"Remove contact? History is retained.",
                    () -> panel.run(() -> { runtime.getContactService().removeContact(peer); return null; },
                            ignored -> { changed.run(); panel.close(); })));
            button(panel.body,view.blocked() ? "Unblock" : "Block…",() -> confirm(panel,
                    view.blocked() ? "Unblock this peer?" : "Block messages from this peer?",
                    () -> panel.run(() -> { runtime.setBlocked(peer,!view.blocked()); return null; },
                            ignored -> { changed.run(); panel.close(); })));
            boolean muted = runtime.getNotificationService().mutedPeers().contains(peer);
            button(panel.body,muted ? "Unmute notifications" : "Mute notifications",() ->
                    panel.run(() -> { runtime.getNotificationService().setMuted(peer,!muted); return null; },
                            ignored -> { changed.run(); panel.close(); }));
            button(panel.body,view.state()==ConversationState.PINNED ? "Unpin" : "Pin",() ->
                    panel.stage(() -> runtime.getChatService().setConversationState(peer,
                            view.state()==ConversationState.PINNED ? ConversationState.NORMAL : ConversationState.PINNED),
                            ignored -> { changed.run(); panel.close(); }));
            button(panel.body,view.state()==ConversationState.ARCHIVED ? "Unarchive" : "Archive",() ->
                    panel.stage(() -> runtime.getChatService().setConversationState(peer,
                            view.state()==ConversationState.ARCHIVED ? ConversationState.NORMAL : ConversationState.ARCHIVED),
                            ignored -> { changed.run(); panel.close(); }));
            button(panel.body,"Clear local history…",() -> confirm(panel,"Permanently clear local history? This cannot be undone.",
                    () -> panel.stage(() -> runtime.getChatService().clearHistory(peer,true),
                            ignored -> { changed.run(); panel.close(); })));
        });
    }

    private void refreshRemoteProfile(Panel panel, Box remote, String peer, ProfileDetails[] shown) {
        if (panel.closed || panel.profilePending) return;
        panel.profilePending = true;
        try {
            worker.execute(() -> {
                try {
                    runtime.requestPeerProfile(peer).whenComplete((result,error) -> GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                        panel.profilePending = false;
                        if (!panel.closed && error == null) {
                            shown[0] = result.orElse(null);
                            showRemote(remote,shown[0]);
                        }
                        return false;
                    }));
                } catch (RuntimeException exception) {
                    GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> { panel.profilePending = false; return false; });
                }
            });
        } catch (RuntimeException exception) { panel.profilePending = false; }
    }

    private static void confirm(Panel panel, String prompt, Runnable action) {
        panel.body.append(label(prompt));
        Box choices = new Box(Orientation.HORIZONTAL,6);
        panel.body.append(choices);
        button(choices,"Confirm",() -> { panel.body.remove(choices); action.run(); });
        button(choices,"Cancel",() -> panel.close());
    }

    private static void showRemote(Box box, ProfileDetails details) {
        clear(box);
        if (details == null) { box.append(label("No shared profile available.")); return; }
        byte[] bytes = details.avatar();
        if (bytes != null) {
            Picture avatar = new Picture();
            avatar.setSizeRequest(100,100);
            avatar.setHalign(Align.START);
            image(avatar,bytes);
            box.append(avatar);
        }
        if (details.status() != null) box.append(label(details.status()));
        if (details.description() != null) box.append(label(details.description()));
    }

    void forward(ConversationMessage message) {
        Panel panel = open("Forward message");
        if (panel == null) return;
        panel.body.append(label("Choose a saved contact. A new encrypted copy will be sent."));
        Entry query = entry(panel.body,"Search contacts","",256);
        Box results = new Box(Orientation.VERTICAL,4);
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
                    button(results,recipient.label()+" · "+recipient.nodeId().substring(0,12),() -> {
                        panel.stage(() -> message.attachment()==null
                                ? runtime.getChatService().forwardText(message.peerId(),message.messageId(),recipient.nodeId())
                                : runtime.getFileOperations().forward(message.peerId(),message.messageId(),recipient.nodeId()).completion(),
                                id -> { changed.run(); panel.close(); });
                    });
                }
            });
        };
        button(panel.body,"Search",() -> { offset[0]=0; load.run(); });
        query.onActivate(() -> { offset[0]=0; load.run(); });
        Box paging = new Box(Orientation.HORIZONTAL,5);
        paging.append(previous); paging.append(next); panel.body.append(paging);
        previous.onClicked(() -> { offset[0]=Math.max(0,offset[0]-50);load.run(); });
        next.onClicked(() -> { offset[0]+=50;load.run(); });
        load.run();
    }

    void search(String peer, Consumer<Jump> jump) {
        Panel panel = open(peer == null ? "Search all history" : "Search conversation");
        if (panel == null) return;
        Entry query = entry(panel.body,"Search text or filename","",256);
        Box results = new Box(Orientation.VERTICAL,5);
        panel.body.append(results);
        final HistorySearchPage.Cursor[] cursor = {null};
        final String[] activeQuery = {""};
        Button next = Button.withLabel("Scan older messages");
        next.setSensitive(false);
        Runnable load = () -> {
            String q = activeQuery[0];
            if (q.isBlank()) return;
            panel.stage(() -> runtime.getChatService().searchHistory(peer,q,50,cursor[0]), page -> {
                clear(results);
                cursor[0] = page.next();
                next.setSensitive(cursor[0]!=null);
                results.append(label(page.hits().size()+" matches · "+page.scanned()+" messages scanned"));
                if (page.hits().isEmpty()) results.append(label(cursor[0]==null ? "No more matches." : "No matches on this page. Scan older messages."));
                for (var hit : page.hits()) {
                    String heading = Instant.ofEpochMilli(hit.createdAt()).toString()+" · "+hit.peerId().substring(0,12);
                    String summary = (hit.fileName()==null ? "" : hit.fileName()+"\n")+hit.preview();
                    button(results,heading+"\n"+summary,() -> panel.run(() -> {
                        var found = runtime.getChatService().historyOffset(hit.peerId(),hit.messageId());
                        if (found.isEmpty()) throw new IllegalArgumentException("Message no longer available");
                        return new Jump(hit.peerId(),runtime.getPeerLabel(hit.peerId()),(found.getAsInt()/50)*50,hit.messageId());
                    }, target -> { panel.close(); jump.accept(target); }));
                }
            });
        };
        Runnable start = () -> {
            activeQuery[0]=query.getText().strip();
            cursor[0]=null;
            next.setSensitive(false);
            load.run();
        };
        button(panel.body,"Search",start);
        query.onActivate(start::run);
        panel.body.append(next);
        next.onClicked(load::run);
    }

    static boolean previewable(io.github.q7nm.spark.messaging.model.FileAttachment file) {
        return file != null && file.localCopyAvailable() && (file.outgoing() || file.delivered())
                && file.size()>0 && file.size()<=io.github.q7nm.spark.files.image.ImageCompression.MAX_INPUT_BYTES
                && ("image/png".equals(file.mediaType()) || "image/jpeg".equals(file.mediaType()));
    }

    void preview(ConversationMessage message) {
        Panel panel = open("Image preview");
        if (panel == null) return;
        panel.body.append(label(message.attachment().fileName()));
        panel.stage(() -> runtime.getFileOperations().previewImage(message.peerId(),message.messageId()), bytes -> {
            Picture picture = new Picture();
            picture.setSizeRequest(380,380);
            picture.setVexpand(true);
            image(picture,bytes);
            panel.body.append(picture);
        });
    }
}
