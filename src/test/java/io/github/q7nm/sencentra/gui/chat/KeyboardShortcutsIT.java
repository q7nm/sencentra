package io.github.q7nm.sencentra.gui.chat;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.gnome.gdk.Gdk;
import org.gnome.gdk.ModifierType;
import org.gnome.glib.MainContext;
import org.gnome.gtk.EventControllerKey;
import org.gnome.gtk.Gtk;
import org.gnome.gtk.PropagationPhase;
import org.gnome.gtk.TextIter;
import org.gnome.gtk.TextView;
import org.gnome.gtk.Window;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@Tag("native-gui")
@EnabledIfEnvironmentVariable(named = "SENCENTRA_X11_KEYBOARD_TEST", matches = "true")
final class KeyboardShortcutsIT {

    @Test
    @Timeout(30)
    void matchesSearchAndPasteWhenSwitchingBetweenEnglishAndRussian() throws Throwable {
        Gtk.init();
        var composer = new TextView();
        var buffer = composer.getBuffer();
        var window = new Window();
        var keys = new EventControllerKey();
        var shortcuts = new ArrayList<String>();
        var letters = new ArrayList<Integer>();
        keys.setPropagationPhase(PropagationPhase.CAPTURE);
        keys.onKeyPressed((key, code, modifiers) -> {
            if (key == Gdk.KEY_f || key == Gdk.KEY_Cyrillic_a)
                letters.add(key);
            if (GtkMainWindow.matchesShortcut(keys, Gdk.KEY_v, ModifierType.CONTROL_MASK))
                shortcuts.add("paste");
            if (GtkMainWindow.matchesShortcut(keys, Gdk.KEY_F, ModifierType.CONTROL_MASK, ModifierType.SHIFT_MASK)) {
                shortcuts.add("local search");
                return true;
            }
            if (GtkMainWindow.matchesShortcut(keys, Gdk.KEY_f, ModifierType.CONTROL_MASK)) {
                shortcuts.add("global search");
                return true;
            }
            return false;
        });
        composer.addController(keys);
        window.setChild(composer);
        window.setDefaultSize(320, 160);
        try (var arena = Arena.ofConfined()) {
            var from = new TextIter(arena);
            var to = new TextIter(arena);
            window.present();
            composer.grabFocus();
            until(window::isActive, "GTK window did not receive focus");
            var keyboard = new X11Keyboard(arena);
            try {
                composer.getClipboard().setText("clipboard text");
                int[] layouts = { Gdk.KEY_f, Gdk.KEY_Cyrillic_a, Gdk.KEY_f };
                for (int index = 0; index < layouts.length; index++) {
                    letters.clear();
                    shortcuts.clear();
                    buffer.setText("old text", -1);
                    keyboard.press(Gdk.KEY_f);
                    until(() -> !letters.isEmpty(), "Letter did not arrive for layout index " + index);
                    assertEquals(List.of(layouts[index]), letters);
                    keyboard.press(Gdk.KEY_Control_L, Gdk.KEY_a);
                    keyboard.press(Gdk.KEY_Control_L, Gdk.KEY_v);
                    keyboard.press(Gdk.KEY_Control_L, Gdk.KEY_f);
                    keyboard.press(Gdk.KEY_Control_L, Gdk.KEY_Alt_L, Gdk.KEY_f);
                    keyboard.press(Gdk.KEY_Control_L, Gdk.KEY_Shift_L, Gdk.KEY_f);
                    until(() -> shortcuts.size() >= 3, "Shortcuts did not arrive: " + shortcuts);
                    until(() -> {
                        buffer.getBounds(from, to);
                        return "clipboard text".equals(buffer.getText(from, to, false));
                    }, "GTK text paste did not replace the selection");
                    assertEquals(List.of("paste", "global search", "local search"), shortcuts);
                    if (index + 1 < layouts.length)
                        keyboard.press(Gdk.KEY_Alt_L, Gdk.KEY_Shift_L);
                }
            } finally {
                keyboard.closeDisplay();
            }
        } finally {
            window.destroy();
        }
    }

    private static void until(BooleanSupplier ready, String message) {
        var context = MainContext.default_();
        long start = System.nanoTime();
        while (!ready.getAsBoolean() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3)) {
            context.iteration(false);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertTrue(ready.getAsBoolean(), message);
    }

    private static final class X11Keyboard {

        private final MethodHandle keycode;
        private final MethodHandle fakeKey;
        private final MethodHandle flush;
        private final MethodHandle close;
        private final MemorySegment display;

        private X11Keyboard(Arena arena) throws Throwable {
            var x11 = SymbolLookup.libraryLookup("libX11.so.6", arena);
            var xtest = SymbolLookup.libraryLookup("libXtst.so.6", arena);
            keycode = bind(x11, "XKeysymToKeycode", FunctionDescriptor.of(JAVA_BYTE, ADDRESS, JAVA_LONG));
            fakeKey = bind(xtest, "XTestFakeKeyEvent", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT,
                    JAVA_LONG));
            flush = bind(x11, "XFlush", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            close = bind(x11, "XCloseDisplay", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            var open = bind(x11, "XOpenDisplay", FunctionDescriptor.of(ADDRESS, ADDRESS));
            display = (MemorySegment) open.invokeExact(MemorySegment.NULL);
            assertNotEquals(MemorySegment.NULL, display, "XOpenDisplay failed");
        }

        private static MethodHandle bind(SymbolLookup lookup, String symbol, FunctionDescriptor descriptor) {
            return Linker.nativeLinker().downcallHandle(lookup.findOrThrow(symbol), descriptor);
        }

        private void press(int... symbols) throws Throwable {
            int[] codes = new int[symbols.length];
            for (int index = 0; index < symbols.length; index++) {
                codes[index] = Byte.toUnsignedInt((byte) keycode.invokeExact(display, (long) symbols[index]));
                assertNotEquals(0, codes[index], "Key is missing from the X11 keymap");
            }
            for (int code : codes)
                assertNotEquals(0, (int) fakeKey.invokeExact(display, code, 1, 0L));
            for (int index = codes.length - 1; index >= 0; index--)
                assertNotEquals(0, (int) fakeKey.invokeExact(display, codes[index], 0, 0L));
            flush.invoke(display);
        }

        private void closeDisplay() throws Throwable {
            close.invoke(display);
        }
    }
}
