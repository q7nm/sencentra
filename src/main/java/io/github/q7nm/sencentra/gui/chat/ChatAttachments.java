package io.github.q7nm.sencentra.gui.chat;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

import org.gnome.adw.ApplicationWindow;
import org.gnome.gdk.DragAction;
import org.gnome.gdk.FileList;
import org.gnome.gdk.Texture;
import org.gnome.gio.File;
import org.gnome.glib.GLib;
import org.gnome.gtk.Box;
import org.gnome.gtk.DropTarget;
import org.gnome.gtk.FileDialog;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.TextView;
import org.javagi.base.GErrorException;
import org.javagi.gobject.InstanceCache;

import io.github.q7nm.sencentra.app.FileOperations;
import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.messaging.model.FileAttachment;

final class ChatAttachments {

    interface Host {

        boolean canAttach();

        String peer();

        String replyId();

        String caption();

        boolean current(ConversationMessage message);

        boolean actionPending();

        void changed();

        void error(String message);

        void restoreFocus();

        void queue(String peer, Supplier<? extends CompletionStage<?>> enqueue);

        void fileAction(Supplier<? extends FileOperations.Operation<?>> operation, String message);
    }

    private final ApplicationWindow window;
    private final NodeRuntime runtime;
    private final ExecutorService media;
    private final AtomicBoolean closed;
    private final TextView composer;
    private final Host host;
    private boolean choosingFile;
    private long attachmentPreparation;

    ChatAttachments(ApplicationWindow window, NodeRuntime runtime, ExecutorService media, AtomicBoolean closed,
            TextView composer, Host host) {
        this.window = window;
        this.runtime = runtime;
        this.media = media;
        this.closed = closed;
        this.composer = composer;
        this.host = host;
    }

    boolean busy() {
        return choosingFile;
    }

    private static Path localPath(File file) {
        if (file == null)
            throw new IllegalArgumentException("No file selected");
        URI uri = URI.create(file.getUri());
        if (!"file".equalsIgnoreCase(uri.getScheme()))
            throw new IllegalArgumentException("Choose a local file");
        return Path.of(uri);
    }

    void installFileDrop(Box conversation) {
        var type = FileList.getType();
        if (type == null)
            return;
        var target = new DropTarget(type, DragAction.COPY);
        target.setPropagationPhase(PropagationPhase.CAPTURE);
        target.onAccept(drop -> drop != null && host.canAttach() && drop.getFormats().containGtype(type));
        target.onDrop((value, x, y) -> {
            if (value == null || !host.canAttach())
                return false;
            try {
                var boxed = value.getBoxed();
                if (boxed == null || boxed.equals(MemorySegment.NULL))
                    return false;
                var list = new FileList(boxed).getFiles();
                if (list.isEmpty())
                    return false;
                if (list.size() != 1) {
                    host.error(tr("Drop one file at a time."));
                    return false;
                }
                var address = list.handle().reinterpret(ValueLayout.ADDRESS.byteSize()).get(ValueLayout.ADDRESS, 0);
                if (address.equals(MemorySegment.NULL))
                    return false;
                InstanceCache.refOnce(address);
                Path source = localPath(list.getFirst());
                String peer = host.peer(), reply = host.replyId(), caption = host.caption();
                choosingFile = true;
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    if (closed.get())
                        return false;
                    host.changed();
                    prepareAttachment(source, peer, reply, caption);
                    return false;
                });
                return true;
            } catch (RuntimeException invalid) {
                finishFileChoice(tr("Choose a local file."));
                return false;
            }
        });
        conversation.addController(target);
    }

    void chooseFile() {
        if (!host.canAttach())
            return;
        String peer = host.peer(), reply = host.replyId(), caption = host.caption();
        FileDialog dialog = new FileDialog();
        dialog.setTitle(tr("Choose a file or image"));
        dialog.setModal(true);
        choosingFile = true;
        host.changed();
        try {
            dialog.open(window, null, result -> {
                Path chosen;
                try {
                    chosen = localPath(dialog.openFinish(result));
                } catch (GErrorException dismissed) {
                    finishFileChoice("");
                    return;
                } catch (IllegalArgumentException invalid) {
                    finishFileChoice(tr("Choose a local file."));
                    return;
                }
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    prepareAttachment(chosen, peer, reply, caption);
                    return false;
                });
            });
        } catch (RuntimeException error) {
            finishFileChoice(tr("Could not open file chooser."));
        }
    }

    private void prepareAttachment(Path source, String peer, String reply, String caption) {
        if (closed.get() || !Objects.equals(host.peer(), peer)) {
            finishFileChoice("");
            return;
        }
        long request = ++attachmentPreparation;
        GLib.timeoutAdd(GLib.PRIORITY_DEFAULT_IDLE, 15000, () -> {
            if (!closed.get() && choosingFile && attachmentPreparation == request)
                finishFileChoice(tr("Attachment preparation timed out."));
            return false;
        });
        try {
            media.execute(() -> {
                if (closed.get())
                    return;
                AttachmentDialog.Preview prepared = null;
                try {
                    prepared = AttachmentDialog.prepare(source);
                } catch (Exception | LinkageError _) {
                }
                AttachmentDialog.Preview preview = prepared;
                if (closed.get()) {
                    if (preview != null)
                        wipe(preview.image());
                    return;
                }
                GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                    if (closed.get() || request != attachmentPreparation || !choosingFile) {
                        if (preview != null)
                            wipe(preview.image());
                        return false;
                    }
                    if (!Objects.equals(host.peer(), peer)) {
                        if (preview != null)
                            wipe(preview.image());
                        finishFileChoice("");
                        return false;
                    }
                    attachmentPreparation++;
                    if (preview == null) {
                        finishFileChoice(tr("Could not open the selected file."));
                        return false;
                    }
                    showAttachment(peer, caption, preview, selection -> {
                        var files = runtime.getFileOperations();
                        return (selection.compressed()
                                ? files.offerImage(peer, source, ImageCompression.Mode.COMPRESSED, selection.caption(),
                                        reply)
                                : files.offer(peer, source, selection.caption(), reply)).completion();
                    }, () -> {
                    });
                    return false;
                });
            });
        } catch (RuntimeException error) {
            finishFileChoice(tr("Could not prepare the attachment."));
        }
    }

    boolean pasteImage() {
        if (!host.canAttach())
            return false;
        var clipboard = composer.getClipboard();
        var formats = clipboard.getFormats();
        var type = Texture.getType();
        if (type == null || formats == null || !formats.containGtype(type))
            return false;
        String peer = host.peer(), reply = host.replyId(), caption = host.caption();
        choosingFile = true;
        host.changed();
        try {
            clipboard.readTextureAsync(null, result -> {
                if (closed.get() || !Objects.equals(host.peer(), peer)) {
                    finishFileChoice("");
                    return;
                }
                try {
                    var texture = clipboard.readTextureFinish(result);
                    if (texture == null || texture.getWidth() <= 0 || texture.getHeight() <= 0
                            || texture.getWidth() > ImageCompression.MAX_DIMENSION
                            || texture.getHeight() > ImageCompression.MAX_DIMENSION
                            || (long) texture.getWidth() * texture.getHeight() > ImageCompression.MAX_PIXELS) {
                        finishFileChoice(tr("Clipboard image exceeds supported dimensions."));
                        return;
                    }
                    media.execute(() -> {
                        if (!closed.get())
                            prepareClipboard(texture, peer, reply, caption);
                    });
                } catch (Exception error) {
                    finishFileChoice(tr("Could not read the clipboard image."));
                }
            });
        } catch (RuntimeException error) {
            finishFileChoice(tr("Could not read the clipboard image."));
        }
        return true;
    }

    private void prepareClipboard(Texture texture, String peer, String reply, String caption) {
        byte[] bytes = null, thumbnail = null;
        try {
            bytes = texture.saveToPngBytes();
            if (bytes == null || bytes.length == 0 || bytes.length > ImageCompression.MAX_INPUT_BYTES)
                throw new IllegalArgumentException("Clipboard image too large");
            thumbnail = ImageCompression.preview(bytes, 340);
            byte[] png = bytes;
            var preview = new AttachmentDialog.Preview("clipboard.png", png.length, thumbnail);
            if (closed.get()) {
                wipe(png);
                wipe(thumbnail);
                return;
            }
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                if (closed.get() || !Objects.equals(host.peer(), peer)) {
                    wipe(png);
                    wipe(preview.image());
                    finishFileChoice("");
                    return false;
                }
                showAttachment(peer, caption, preview, selection -> runtime.getFileOperations()
                        .offerClipboardImage(peer, png,
                                selection.compressed() ? ImageCompression.Mode.COMPRESSED
                                        : ImageCompression.Mode.ORIGINAL,
                                selection.caption(), reply)
                        .completion(), () -> wipe(png));
                return false;
            });
        } catch (Exception error) {
            wipe(bytes);
            wipe(thumbnail);
            GLib.idleAdd(GLib.PRIORITY_DEFAULT_IDLE, () -> {
                finishFileChoice(tr("Could not prepare the clipboard image."));
                return false;
            });
        }
    }

    private void showAttachment(String peer, String caption, AttachmentDialog.Preview preview,
            Function<AttachmentDialog.Selection, CompletionStage<?>> enqueue, Runnable cleanup) {
        try {
            AttachmentDialog.show(window, preview, caption, selection -> {
                choosingFile = false;
                if (closed.get() || !Objects.equals(host.peer(), peer) || host.actionPending()) {
                    cleanup.run();
                    host.changed();
                    return;
                }
                try {
                    host.queue(peer, () -> enqueue.apply(selection));
                } finally {
                    cleanup.run();
                }
            }, () -> {
                cleanup.run();
                finishFileChoice("");
            });
        } catch (RuntimeException | LinkageError error) {
            wipe(preview.image());
            cleanup.run();
            finishFileChoice(tr("Could not display the attachment."));
            System.err.println("[sencentra] Attachment dialog failed: " + error.getClass().getSimpleName());
        }
    }

    private static void wipe(byte[] bytes) {
        if (bytes != null)
            Arrays.fill(bytes, (byte) 0);
    }

    private void finishFileChoice(String error) {
        attachmentPreparation++;
        choosingFile = false;
        if (closed.get())
            return;
        host.changed();
        if (!error.isEmpty())
            host.error(error);
        host.restoreFocus();
    }

    void chooseExport(ConversationMessage message) {
        if (!host.current(message) || choosingFile || !message.attachment().canExport())
            return;
        FileAttachment file = message.attachment();
        FileDialog dialog = new FileDialog();
        dialog.setTitle(tr("Save verified file"));
        dialog.setModal(true);
        String name = file.fileName();
        if (name != null && !name.isBlank() && !name.equals(".") && !name.equals("..")
                && name.chars().noneMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c))) {
            dialog.setInitialName(name);
        }
        choosingFile = true;
        host.changed();
        dialog.save(window, null, result -> {
            Path destination = null;
            try {
                destination = localPath(dialog.saveFinish(result));
            } catch (GErrorException dismissed) {
            } catch (IllegalArgumentException invalid) {
                if (!closed.get())
                    host.error(tr("Choose a local destination."));
            } finally {
                choosingFile = false;
            }
            if (closed.get())
                return;
            host.changed();
            if (destination == null || !host.current(message)) {
                host.restoreFocus();
                return;
            }
            Path chosen = destination;
            host.fileAction(() -> runtime.getFileOperations().export(file.transferId(), chosen),
                    tr("Verified file saved."));
        });
    }
}
