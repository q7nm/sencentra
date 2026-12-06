package io.github.q7nm.sencentra.gui.notifications;

import java.awt.Toolkit;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.LineUnavailableException;

final class NotificationSound {

    private static final int RATE = 16000;
    private long lastPlayed;
    private boolean reported;

    void play(String platform) {
        long now = System.nanoTime();
        if (lastPlayed != 0 && now - lastPlayed < 350_000_000L)
            return;
        lastPlayed = now;
        byte[] audio = chime();
        boolean played = false;
        if ("linux".equals(platform))
            played = command(audio, "paplay", "--raw", "--format=s16le", "--rate=16000", "--channels=1");
        if (!played)
            played = javaSound(audio);
        if (!played && "linux".equals(platform))
            played = command(null, "canberra-gtk-play", "-i", "message-new-instant");
        if (!played && "mac".equals(platform))
            played = command(null, "/usr/bin/afplay", "/System/Library/Sounds/Glass.aiff");
        if (!played && "windows".equals(platform)) {
            try {
                Toolkit.getDefaultToolkit().beep();
                played = true;
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        if (!played && !reported) {
            reported = true;
            System.err.println("[sencentra] Notification sound unavailable");
        }
    }

    static byte[] chime() {
        int count = RATE * 180 / 1000;
        byte[] result = new byte[count * 2];
        for (int i = 0; i < count; i++) {
            double t = i / (double) RATE;
            double envelope = Math.min(1, t / 0.008) * Math.max(0, 1 - t / 0.18);
            double signal = Math.sin(2 * Math.PI * (t < 0.09 ? 660 : 880) * t);
            int sample = (int) (6000 * envelope * signal);
            result[2 * i] = (byte) sample;
            result[2 * i + 1] = (byte) (sample >> 8);
        }
        return result;
    }

    private static boolean javaSound(byte[] audio) {
        AudioFormat format = new AudioFormat(RATE, 16, 1, true, false);
        try (Clip clip = AudioSystem.getClip()) {
            clip.open(format, audio, 0, audio.length);
            clip.start();
            Thread.sleep(220);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (LineUnavailableException | RuntimeException | LinkageError e) {
            return false;
        }
    }

    private static boolean command(byte[] input, String... args) {
        Process process = null;
        try {
            process = new ProcessBuilder(args).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var out = process.getOutputStream()) {
                if (input != null)
                    out.write(input);
            }
            return process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            if (process != null && process.isAlive())
                process.destroyForcibly();
        }
    }
}
