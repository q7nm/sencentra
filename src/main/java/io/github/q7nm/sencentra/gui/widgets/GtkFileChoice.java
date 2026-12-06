package io.github.q7nm.sencentra.gui.widgets;

import java.net.URI;
import java.nio.file.Path;
import java.util.function.Consumer;

import org.gnome.gio.File;
import org.gnome.gtk.FileDialog;
import org.gnome.gtk.Window;

public final class GtkFileChoice {

    public enum Mode {

        OPEN, SAVE, DIRECTORY
    }

    private GtkFileChoice() {
    }

    public static void choose(Window parent, String title, Mode mode, String suggestedName, Consumer<Path> done) {
        FileDialog dialog = new FileDialog();
        dialog.setTitle(title);
        dialog.setModal(true);
        if (suggestedName != null)
            dialog.setInitialName(suggestedName);
        if (mode == Mode.OPEN)
            dialog.open(parent, null, result -> {
                Path path = null;
                try {
                    path = local(dialog.openFinish(result));
                } catch (Exception ignored) {
                }
                done.accept(path);
            });
        else if (mode == Mode.SAVE)
            dialog.save(parent, null, result -> {
                Path path = null;
                try {
                    path = local(dialog.saveFinish(result));
                } catch (Exception ignored) {
                }
                done.accept(path);
            });
        else
            dialog.selectFolder(parent, null, result -> {
                Path path = null;
                try {
                    path = local(dialog.selectFolderFinish(result));
                } catch (Exception ignored) {
                }
                done.accept(path);
            });
    }

    private static Path local(File file) {
        if (file == null)
            return null;
        URI uri = URI.create(file.getUri());
        return "file".equalsIgnoreCase(uri.getScheme()) ? Path.of(uri) : null;
    }
}
