package io.github.q7nm.sencentra.gui.notifications;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;

import java.io.IOException;

import io.github.q7nm.sencentra.config.ProfileLimits;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

final class LinuxNotifications implements DesktopNotifications.Backend {
    private final Arena libraries = Arena.ofShared();
    private final MethodHandle create, show, unref, hint, bool, loaderNew, loaderWrite, loaderClose, loaderPixbuf,
            setImage;

    LinuxNotifications() throws Throwable {
        try {
            var notify = SymbolLookup.libraryLookup("libnotify.so.4", libraries);
            var object = SymbolLookup.libraryLookup("libgobject-2.0.so.0", libraries);
            var glib = SymbolLookup.libraryLookup("libglib-2.0.so.0", libraries);
            var pixbuf = SymbolLookup.libraryLookup("libgdk_pixbuf-2.0.so.0", libraries);
            var init = bind(notify, "notify_init", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            try (var call = Arena.ofConfined()) {
                if ((int) init.invokeExact(call.allocateFrom("Sencentra")) == 0)
                    throw new IOException("libnotify init failed");
            }
            create = bind(notify, "notify_notification_new", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS));
            show = bind(notify, "notify_notification_show", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            unref = bind(object, "g_object_unref", FunctionDescriptor.ofVoid(ADDRESS));
            hint = bind(notify, "notify_notification_set_hint", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS));
            bool = bind(glib, "g_variant_new_boolean", FunctionDescriptor.of(ADDRESS, JAVA_INT));
            loaderNew = bind(pixbuf, "gdk_pixbuf_loader_new", FunctionDescriptor.of(ADDRESS));
            loaderWrite = bind(pixbuf, "gdk_pixbuf_loader_write",
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
            loaderClose = bind(pixbuf, "gdk_pixbuf_loader_close", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            loaderPixbuf = bind(pixbuf, "gdk_pixbuf_loader_get_pixbuf", FunctionDescriptor.of(ADDRESS, ADDRESS));
            setImage = bind(notify, "notify_notification_set_image_from_pixbuf",
                    FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));
        } catch (Throwable error) {
            libraries.close();
            throw error;
        }
    }

    private static MethodHandle bind(SymbolLookup symbols, String name, FunctionDescriptor type) {
        return Linker.nativeLinker().downcallHandle(symbols.find(name).orElseThrow(), type);
    }

    static String escapeBody(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    @Override
    public void show(String title, String body, byte[] avatar) throws Throwable {
        try (var call = Arena.ofConfined()) {
            MemorySegment notification = (MemorySegment) create.invokeExact(call.allocateFrom(title),
                    call.allocateFrom(escapeBody(body)), call.allocateFrom("dialog-information"));
            if (notification.equals(MemorySegment.NULL))
                throw new IOException("Could not create notification");
            MemorySegment loader = MemorySegment.NULL;
            try {
                if (avatar != null && avatar.length > 0 && avatar.length <= ProfileLimits.MAX_AVATAR_BYTES) {
                    try {
                        ImageCompression.validateProfileAvatar(avatar);
                        loader = (MemorySegment) loaderNew.invokeExact();
                        if (!loader.equals(MemorySegment.NULL)) {
                            var data = call.allocate(avatar.length);
                            data.copyFrom(MemorySegment.ofArray(avatar));
                            int written;
                            try {
                                written = (int) loaderWrite.invokeExact(loader, data, (long) avatar.length,
                                        MemorySegment.NULL);
                            } finally {
                                data.fill((byte) 0);
                            }
                            int complete = (int) loaderClose.invokeExact(loader, MemorySegment.NULL);
                            if (written != 0 && complete != 0) {
                                var image = (MemorySegment) loaderPixbuf.invokeExact(loader);
                                if (!image.equals(MemorySegment.NULL))
                                    setImage.invokeExact(notification, image);
                            }
                        }
                    } catch (Exception | LinkageError ignored) {
                    }
                }
                MemorySegment value = (MemorySegment) bool.invokeExact(1);
                hint.invokeExact(notification, call.allocateFrom("suppress-sound"), value);
                if ((int) show.invokeExact(notification, MemorySegment.NULL) == 0)
                    throw new IOException("Notification server unavailable");
            } finally {
                unref.invokeExact(notification);
                if (!loader.equals(MemorySegment.NULL))
                    unref.invokeExact(loader);
            }
        }
    }

    @Override
    public void close() {
        // Keep the native libraries loaded for libnotify's process-global state.
    }
}
