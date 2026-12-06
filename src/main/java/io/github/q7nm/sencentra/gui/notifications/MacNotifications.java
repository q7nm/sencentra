package io.github.q7nm.sencentra.gui.notifications;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

final class MacNotifications implements DesktopNotifications.Backend {

    static String literal(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    @Override
    public void show(String title, String body, byte[] avatar) throws Exception {
        String script = "display notification " + literal(body) + " with title " + literal(title)
                + "\n";
        Process process = new ProcessBuilder("/usr/bin/osascript", "-")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            try (var input = process.getOutputStream()) {
                input.write(script.getBytes(StandardCharsets.UTF_8));
            }
            if (!process.waitFor(5, TimeUnit.SECONDS))
                throw new IOException("Notification timed out");
            if (process.exitValue() != 0)
                throw new IOException("Notification failed");
        } finally {
            if (process.isAlive())
                process.destroyForcibly();
        }
    }
}
