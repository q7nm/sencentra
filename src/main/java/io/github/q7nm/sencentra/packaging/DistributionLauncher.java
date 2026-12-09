package io.github.q7nm.sencentra.packaging;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import io.github.q7nm.sencentra.SencentraApplication;

public final class DistributionLauncher {

    private static final String LIBS = "META-INF/sencentra-libs/";

    private DistributionLauncher() {
    }

    public static void main(String[] args) throws Exception {
        Path jar = Path.of(DistributionLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toRealPath();
        if (!Files.isRegularFile(jar))
            throw new IOException("Run the packaged Sencentra JAR");
        List<String> options = new ArrayList<>(Arrays.asList(args));
        boolean cli = options.remove("--cli");
        boolean check = options.remove("--package-check");
        boolean guiCheck = options.remove("--package-gui-check");
        boolean desktop = !cli && !check && !guiCheck && !options.contains("--help")
                && !options.contains("--restore");
        if (desktop && !options.contains("--gui"))
            options.addFirst("--gui");
        if (Boolean.getBoolean("sencentra.launch.direct")) {
            if (check || guiCheck)
                PackageCheck.main(guiCheck ? new String[] { "--gui" } : new String[0]);
            else
                SencentraApplication.main(options.toArray(String[]::new));
            return;
        }

        boolean thin;
        try (JarFile archive = new JarFile(jar.toFile())) {
            thin = archive.getManifest().getMainAttributes().getValue("Class-Path") != null;
        }
        Path temp = Files.createTempDirectory("sencentra-launch-");
        temp.toFile().deleteOnExit();
        Process child = null;
        Thread shutdown = null;
        int result = 1;
        try {
            List<String> classpath = new ArrayList<>();
            classpath.add(jar.toString());
            if (!thin) {
                try (JarFile archive = new JarFile(jar.toFile())) {
                    for (var entry : archive.stream().filter(e -> !e.isDirectory() && e.getName().startsWith(LIBS))
                            .toList()) {
                        String name = entry.getName().substring(LIBS.length());
                        if (!name.matches("[A-Za-z0-9._+~-]+[.]jar") || name.contains(".."))
                            throw new IOException("Invalid embedded dependency name");
                        Path target = temp.resolve(name);
                        try (var input = archive.getInputStream(entry)) {
                            Files.copy(input, target);
                        }
                        target.toFile().deleteOnExit();
                        classpath.add(target.toString());
                    }
                }
            }
            if (!thin && classpath.size() == 1)
                throw new IOException("Distribution has no embedded dependencies");
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            boolean windows = os.contains("win") && !os.contains("darwin"),
                    mac = os.contains("mac") || os.contains("darwin");
            String executable = windows && desktop ? "javaw.exe" : windows ? "java.exe" : "java";
            Path executablePath = Path.of(System.getProperty("java.home"), "bin", executable);
            if (!Files.isRegularFile(executablePath))
                throw new IOException("Java launcher missing: " + executable);
            List<String> command = new ArrayList<>(
                    List.of(executablePath.toString(), "--enable-native-access=ALL-UNNAMED"));
            if (mac && (desktop || guiCheck)) {
                command.add("-XstartOnFirstThread");
                command.add("-Xdock:name=Sencentra");
            }
            if (mac && (desktop || guiCheck || check))
                command.add("-Djava.awt.headless=true");
            ProcessBuilder process = new ProcessBuilder();
            Map<String, String> env = process.environment();
            String bundle = System.getProperty("sencentra.bundle.root");
            if (mac && desktop && bundle != null) {
                Path dockIcon = Path.of(bundle, "Sencentra.icns");
                if (Files.isRegularFile(dockIcon))
                    command.add("-Xdock:icon=" + dockIcon.toAbsolutePath());
            }
            if (bundle != null) {
                Path gtk = Path.of(bundle, "gtk").toRealPath();
                Path lib = gtk.resolve(windows ? "bin" : "lib");
                if (!Files.isDirectory(lib))
                    throw new IOException("Bundled GTK libraries missing");
                command.add("-Djava.library.path=" + lib);
                command.add("-Dsencentra.locale.dir=" + Path.of(bundle, "locale"));
                command.add("-Dsencentra.native.lib=" + lib);
                prepend(env, windows ? "PATH" : mac ? "DYLD_LIBRARY_PATH" : "LD_LIBRARY_PATH", lib);
                env.put("GTK_DATA_PREFIX", gtk.toString());
                env.put("GTK_EXE_PREFIX", gtk.toString());
                env.put("GSETTINGS_SCHEMA_DIR", gtk.resolve("share/glib-2.0/schemas").toString());
                if (!windows && !mac && (!env.containsKey("XDG_DATA_DIRS") || env.get("XDG_DATA_DIRS").isBlank()))
                    env.put("XDG_DATA_DIRS", "/usr/local/share:/usr/share");
                prepend(env, "XDG_DATA_DIRS", gtk.resolve("share"));
                if (Files.isRegularFile(gtk.resolve("etc/fonts/fonts.conf"))) {
                    env.put("FONTCONFIG_PATH", gtk.resolve("etc/fonts").toString());
                    env.put("FONTCONFIG_FILE", gtk.resolve("etc/fonts/fonts.conf").toString());
                }
                Path template = gtk.resolve("loaders.cache.in");
                if (Files.isRegularFile(template)) {
                    String prefix = gtk.toString().replace('\\', '/').replace("\"", "\\\"");
                    Path cache = temp.resolve("loaders.cache");
                    Files.writeString(cache,
                            Files.readString(template, StandardCharsets.UTF_8).replace("@SENCENTRA_GTK@", prefix),
                            StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                    cache.toFile().deleteOnExit();
                    env.put("GDK_PIXBUF_MODULE_FILE", cache.toString());
                }
                env.remove("GI_TYPELIB_PATH");
            }
            command.add("-cp");
            command.add(String.join(File.pathSeparator, classpath));
            command.add(check || guiCheck ? "io.github.q7nm.sencentra.packaging.PackageCheck"
                    : "io.github.q7nm.sencentra.SencentraApplication");
            if (guiCheck)
                command.add("--gui");
            if (!check && !guiCheck)
                command.addAll(options);
            process.command(command);
            process.inheritIO();
            child = process.start();
            Process running = child;
            shutdown = new Thread(() -> {
                if (running.isAlive())
                    running.destroy();
            }, "sencentra-launch-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            result = child.waitFor();
        } finally {
            if (child != null && child.isAlive())
                child.destroyForcibly();
            if (shutdown != null)
                Runtime.getRuntime().removeShutdownHook(shutdown);
            try (Stream<Path> files = Files.walk(temp)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException _) {
                    }
                }
            }
        }
        if (result != 0)
            System.exit(result);
    }

    private static void prepend(Map<String, String> env, String key, Path directory) {
        String previous = env.get(key);
        env.put(key, directory + (previous == null || previous.isBlank() ? "" : File.pathSeparator + previous));
    }
}
