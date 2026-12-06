package io.github.q7nm.sencentra.gui;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.util.Locale;

public final class MacWindowActivation {

    private MacWindowActivation() {
    }

    public static void activateAfterPresent() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac"))
            return;
        try {
            activate();
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError fatal)
                throw fatal;
            System.err.println("[sencentra] macOS foreground activation unavailable: "
                    + failure.getClass().getSimpleName() + ": " + failure.getMessage());
        }
    }

    private static void activate() throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            var linker = Linker.nativeLinker();
            var objc = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", Arena.global());
            SymbolLookup.libraryLookup("/System/Library/Frameworks/AppKit.framework/AppKit", Arena.global());
            var getClass = linker.downcallHandle(objc.find("objc_getClass").orElseThrow(),
                    FunctionDescriptor.of(ADDRESS, ADDRESS));
            var selector = linker.downcallHandle(objc.find("sel_registerName").orElseThrow(),
                    FunctionDescriptor.of(ADDRESS, ADDRESS));
            var msg = objc.find("objc_msgSend").orElseThrow();
            var shared = linker.downcallHandle(msg, FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
            var policy = linker.downcallHandle(msg, FunctionDescriptor.of(JAVA_BYTE, ADDRESS, ADDRESS, JAVA_LONG));
            var foreground = linker.downcallHandle(msg, FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_BYTE));
            MemorySegment cls = (MemorySegment) getClass.invokeExact(arena.allocateFrom("NSApplication"));
            if (cls.equals(MemorySegment.NULL))
                throw new IllegalStateException("NSApplication unavailable");
            MemorySegment app = (MemorySegment) shared.invokeExact(cls,
                    (MemorySegment) selector.invokeExact(arena.allocateFrom("sharedApplication")));
            if (app.equals(MemorySegment.NULL))
                throw new IllegalStateException("NSApplication unavailable");
            byte accepted = (byte) policy.invokeExact(app,
                    (MemorySegment) selector.invokeExact(arena.allocateFrom("setActivationPolicy:")), 0L);
            if (accepted == 0)
                System.err.println("[sencentra] macOS activation policy rejected");
            foreground.invokeExact(app,
                    (MemorySegment) selector.invokeExact(arena.allocateFrom("activateIgnoringOtherApps:")), (byte) 1);
        }
    }
}
