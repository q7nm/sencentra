package io.github.q7nm.spark.gui.notifications;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.io.IOException;
import static java.lang.foreign.ValueLayout.*;

final class LinuxNotifications implements DesktopNotifications.Backend {
    private final Arena libraries = Arena.ofShared();
    private final MethodHandle create,show,unref,hint,bool,string;
    LinuxNotifications() throws Throwable {
        try {
            var notify=SymbolLookup.libraryLookup("libnotify.so.4",libraries);
            var object=SymbolLookup.libraryLookup("libgobject-2.0.so.0",libraries);
            var glib=SymbolLookup.libraryLookup("libglib-2.0.so.0",libraries);
            var init=bind(notify,"notify_init",FunctionDescriptor.of(JAVA_INT,ADDRESS));
            try(var call=Arena.ofConfined()){
                if((int)init.invokeExact(call.allocateFrom("SPARK"))==0)throw new IOException("libnotify init failed");
            }
            create=bind(notify,"notify_notification_new",FunctionDescriptor.of(ADDRESS,ADDRESS,ADDRESS,ADDRESS));
            show=bind(notify,"notify_notification_show",FunctionDescriptor.of(JAVA_INT,ADDRESS,ADDRESS));
            unref=bind(object,"g_object_unref",FunctionDescriptor.ofVoid(ADDRESS));
            hint=bind(notify,"notify_notification_set_hint",FunctionDescriptor.ofVoid(ADDRESS,ADDRESS,ADDRESS));
            bool=bind(glib,"g_variant_new_boolean",FunctionDescriptor.of(ADDRESS,JAVA_INT));
            string=bind(glib,"g_variant_new_string",FunctionDescriptor.of(ADDRESS,ADDRESS));
        } catch(Throwable error) {
            libraries.close();
            throw error;
        }
    }

    private static MethodHandle bind(SymbolLookup symbols,String name,FunctionDescriptor type) {
        return Linker.nativeLinker().downcallHandle(symbols.find(name).orElseThrow(),type);
    }

    static String escapeBody(String text) {
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");
    }

    @Override public void show(String title,String body,boolean sound) throws Throwable {
        try(var call=Arena.ofConfined()) {
            MemorySegment notification=(MemorySegment)create.invokeExact(call.allocateFrom(title),
                    call.allocateFrom(escapeBody(body)),call.allocateFrom("dialog-information"));
            if(notification.equals(MemorySegment.NULL))throw new IOException("Could not create notification");
            try {
                MemorySegment value=(MemorySegment)bool.invokeExact(sound?0:1);
                hint.invokeExact(notification,call.allocateFrom("suppress-sound"),value);
                if(sound) {
                    MemorySegment name=(MemorySegment)string.invokeExact(call.allocateFrom("message-new-instant"));
                    hint.invokeExact(notification,call.allocateFrom("sound-name"),name);
                }
                if((int)show.invokeExact(notification,MemorySegment.NULL)==0)
                    throw new IOException("Notification server unavailable");
            } finally { unref.invokeExact(notification); }
        }
    }

    @Override public void close() {
        // Keep the native libraries loaded for libnotify's process-global state.
    }
}
