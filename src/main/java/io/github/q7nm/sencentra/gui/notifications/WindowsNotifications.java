package io.github.q7nm.sencentra.gui.notifications;

import java.awt.AWTException;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;

final class WindowsNotifications implements DesktopNotifications.Backend {

    private final SystemTray tray;
    private final TrayIcon icon;

    WindowsNotifications() throws AWTException {
        if (!SystemTray.isSupported())
            throw new UnsupportedOperationException("System tray unavailable");
        tray = SystemTray.getSystemTray();
        var image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(new Color(53, 132, 228));
            g.fillRoundRect(1, 1, 30, 30, 8, 8);
            g.setColor(Color.WHITE);
            g.fillPolygon(new int[] { 18, 8, 16, 12, 24, 17, 21 }, new int[] { 4, 19, 19, 28, 12, 12, 4 }, 7);
        } finally {
            g.dispose();
        }
        icon = new TrayIcon(image, "Sencentra");
        icon.setImageAutoSize(true);
        tray.add(icon);
    }

    @Override
    public void show(String title, String body, byte[] avatar) {
        icon.displayMessage(title, body, TrayIcon.MessageType.INFO);
    }

    @Override
    public void close() {
        tray.remove(icon);
    }
}
