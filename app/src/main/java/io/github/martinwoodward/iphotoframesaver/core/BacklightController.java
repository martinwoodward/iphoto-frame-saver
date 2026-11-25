package io.github.martinwoodward.iphotoframesaver.core;

import java.io.IOException;

/**
 * Turns a panel backlight off and back on through one numeric sysfs node, persisting the
 * prior level before switching off so it can be restored after races or process death.
 */
public final class BacklightController {
    /** The only node this app writes: the Allwinner display backlight verified on the target frame. */
    public static final String NODE = "/sys/class/disp/disp/attr/lcdbl";
    public static final int MAX = 255;
    public static final int NONE = -1;

    public interface Node {
        int read() throws IOException;
        void write(int value) throws IOException;
    }

    /** Durable storage for the level to restore; {@link #saved()} returns {@link #NONE} when nothing is pending. */
    public interface Store {
        int saved();
        boolean save(int value);
        boolean clear();
    }

    private final Node node;
    private final Store store;

    public BacklightController(Node node, Store store) {
        this.node = node;
        this.store = store;
    }

    public static int parse(String text) throws IOException {
        String value = text == null ? "" : text.trim();
        if (!value.matches("[0-9]{1,3}")) throw new IOException("Unexpected backlight value.");
        int level = Integer.parseInt(value);
        if (level > MAX) throw new IOException("Unexpected backlight value.");
        return level;
    }

    public static String readCommand() { return "cat " + NODE; }

    public static String writeCommand(int level) {
        if (level < 0 || level > MAX) throw new IllegalArgumentException("Invalid backlight level.");
        return "echo " + level + " > " + NODE;
    }

    public boolean pending() { return store.saved() != NONE; }

    public synchronized void off() throws IOException {
        int current = node.read();
        if (current != 0) {
            if (!store.save(current)) throw new IOException("The current backlight level could not be saved.");
        } else if (!pending()) {
            throw new IOException("The backlight is already off and its normal level is unknown.");
        }
        try {
            node.write(0);
            if (node.read() != 0) throw new IOException("The backlight did not switch off.");
        } catch (IOException e) {
            try { restore(); } catch (IOException ignored) { /* Still pending; a later restore retries. */ }
            throw e;
        }
    }

    /** Returns true when a saved level was written back and confirmed. */
    public synchronized boolean restore() throws IOException {
        int saved = store.saved();
        if (saved == NONE) return false;
        if (saved < 1 || saved > MAX) {
            store.clear();
            throw new IOException("The saved backlight level was invalid.");
        }
        node.write(saved);
        if (node.read() != saved) throw new IOException("The backlight level could not be restored.");
        if (!store.clear()) throw new IOException("The restored backlight level could not be recorded.");
        return true;
    }

    public synchronized int probe() throws IOException { return node.read(); }
}
