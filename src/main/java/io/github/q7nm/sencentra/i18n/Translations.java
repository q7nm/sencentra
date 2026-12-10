package io.github.q7nm.sencentra.i18n;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import org.gnome.glib.GLib;

public final class Translations {

    private static final String DOMAIN = "sencentra";
    private static final boolean ENABLED = bind();

    private Translations() {
    }

    public static String tr(String message) {
        return ENABLED ? GLib.dgettext(DOMAIN, message) : message;
    }

    public static String trc(String context, String message) {
        return ENABLED ? GLib.dpgettext2(DOMAIN, context, message) : message;
    }

    public static String trn(String singular, String plural, int count) {
        return ENABLED ? GLib.dngettext(DOMAIN, singular, plural, count) : count == 1 ? singular : plural;
    }

    private static boolean bind() {
        String directory = System.getProperty("sencentra.locale.dir", "");
        if (directory.isBlank() || !Files.isDirectory(Path.of(directory)))
            return false;

        var linker = Linker.nativeLinker();
        var system = linker.defaultLookup();
        var os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        try (var strings = Arena.ofConfined()) {
            SymbolLookup intl = system;
            if (os.startsWith("windows") || os.startsWith("mac")) {
                Path lib = Path.of(System.getProperty("sencentra.native.lib"));
                intl = SymbolLookup.libraryLookup(lib.resolve(os.startsWith("windows")
                        ? "libintl-8.dll" : "libintl.8.dylib"), Arena.global());
            }
            var setLocale = intl.find("libintl_setlocale").or(() -> system.find("setlocale")).orElseThrow();
            var locale = linker.downcallHandle(setLocale,
                    FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS));
            var localeResult = (MemorySegment) locale.invokeExact(os.startsWith("linux") ? 5 : os.startsWith("mac") ? 6 : 0,
                    strings.allocateFrom(""));
            if (localeResult.equals(MemorySegment.NULL))
                return false;
            var bindDomain = linker.downcallHandle(symbol(intl, "bindtextdomain"),
                    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
            var bindCodeset = linker.downcallHandle(symbol(intl, "bind_textdomain_codeset"),
                    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
            var domain = strings.allocateFrom(DOMAIN);
            var result = (MemorySegment) bindDomain.invokeExact(domain, strings.allocateFrom(directory));
            var codeset = (MemorySegment) bindCodeset.invokeExact(domain, strings.allocateFrom("UTF-8"));
            return !result.equals(MemorySegment.NULL) && !codeset.equals(MemorySegment.NULL);
        } catch (RuntimeException | LinkageError failure) {
            System.err.println("Could not initialize Sencentra translations: " + failure.getMessage());
            return false;
        } catch (Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Could not invoke gettext", failure);
        }
    }

    private static MemorySegment symbol(SymbolLookup library, String name) {
        return library.find(name).or(() -> library.find("libintl_" + name)).orElseThrow();
    }
}
