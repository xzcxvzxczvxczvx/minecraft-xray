package prism;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.HashMap;
import java.util.Map;

// In-game settings GUI. Rendered with Java2D (smooth fonts) on a BACKGROUND
// thread into an RGBA image, then the render thread only blits it as a texture
// via GlBridge.uploadPanel. Keeping Java2D OFF the render thread avoids the
// native-font crashes. Keyboard: PERIOD open/close, UP/DOWN move, LEFT/RIGHT change.
public class Menu {
    private final Config cfg;
    private final Runnable onOreChange;

    private static final int K_MENU = 46, K_UP = 265, K_DOWN = 264, K_LEFT = 263, K_RIGHT = 262;
    private boolean open, wasOpen;
    private int cursor;
    private final Map<Integer, Boolean> prev = new HashMap<>();

    private static final int ROWS = 7;
    private int orePreset;

    private static final int W = 300, H = 392;

    // background-raster handoff
    private volatile boolean running = true, needRaster;
    private volatile int[] published;      // latest RGBA-byte image
    private volatile int rasterSeq;
    private int uploadedSeq = -1;
    private Thread worker;

    public Menu(Config cfg, Runnable onOreChange) {
        this.cfg = cfg; this.onOreChange = onOreChange;
        orePreset = cfg.oreList.length == 1 ? 0 : (cfg.oreList.length == 0 ? 2 : 1);
    }

    private void ensureWorker() {
        if (worker != null) return;
        worker = new Thread(this::rasterLoop, "prism-menu-raster");
        worker.setDaemon(true);
        worker.start();
    }

    public void stop() {
        running = false;
        try { GlBridge.uploadPanel(null, 0, 0, 0, 0, 0, 0, false); } catch (Throwable ignore) {}
    }

    private boolean edge(GameAccess ga, int key) {
        boolean now = ga.keyDown(key), was = prev.getOrDefault(key, false);
        prev.put(key, now);
        return now && !was;
    }

    public void update(GameAccess ga) {
        ensureWorker();
        if (edge(ga, K_MENU)) { open = !open; needRaster = true; }
        if (!open) return;
        if (edge(ga, K_UP))   { cursor = (cursor + ROWS - 1) % ROWS; needRaster = true; }
        if (edge(ga, K_DOWN)) { cursor = (cursor + 1) % ROWS; needRaster = true; }
        if (edge(ga, K_LEFT))  { adjust(-1); needRaster = true; }
        if (edge(ga, K_RIGHT)) { adjust(+1); needRaster = true; }
    }

    private void adjust(int d) {
        switch (cursor) {
            case 0 -> cfg.boxes = !cfg.boxes;
            case 1 -> cfg.minimap = !cfg.minimap;
            case 2 -> cfg.bob = !cfg.bob;
            case 3 -> cfg.chunkRadius = Math.max(1, Math.min(12, cfg.chunkRadius + d));
            case 4 -> { orePreset = (orePreset + d + 3) % 3; applyOrePreset(); }
            case 5 -> cfg.maxOres = Math.max(500, Math.min(20000, cfg.maxOres + d * 500));
            case 6 -> cfg.espIntervalMs = Math.max(250, Math.min(5000, cfg.espIntervalMs + d * 250));
        }
    }

    private void applyOrePreset() {
        cfg.oreList = switch (orePreset) {
            case 0 -> new String[]{"diamond"};
            case 2 -> new String[0];
            default -> new String[]{"diamond","emerald","gold","lapis","debris"};
        };
        if (onOreChange != null) onOreChange.run();
    }

    private String row(int i) {
        return switch (i) {
            case 0 -> "Boxes:  " + onoff(cfg.boxes);
            case 1 -> "Minimap:  " + onoff(cfg.minimap);
            case 2 -> "View-bob lock:  " + onoff(cfg.bob);
            case 3 -> "Range:  " + (cfg.chunkRadius * 16) + " blk";
            case 4 -> "Ores:  " + (orePreset == 0 ? "Diamond" : orePreset == 2 ? "All" : "Valuable");
            case 5 -> "Max ores:  " + cfg.maxOres;
            case 6 -> "Rescan:  " + cfg.espIntervalMs + " ms";
            default -> "";
        };
    }
    private static String onoff(boolean b) { return b ? "ON" : "OFF"; }

    // ---- render thread: just upload the latest background-rendered image ----
    public void render(float aspX) {
        if (!open) {
            if (wasOpen) { GlBridge.uploadPanel(null, 0, 0, 0, 0, 0, 0, false); wasOpen = false; uploadedSeq = -1; }
            return;
        }
        wasOpen = true;
        int[] p = published;
        if (p != null && rasterSeq != uploadedSeq) {
            float hNdc = 0.95f, wNdc = hNdc * ((float) W / H) * aspX;
            float x0 = -0.97f, y1 = 0.92f, x1 = x0 + wNdc, y0 = y1 - hNdc;
            GlBridge.uploadPanel(p, W, H, x0, y0, x1, y1, true);
            uploadedSeq = rasterSeq;
        }
    }

    // ---- background thread: Java2D raster ----
    private void rasterLoop() {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
        while (running) {
            if (needRaster) {
                needRaster = false;
                try {
                    raster(img);
                    int[] argb = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
                    int[] out = new int[argb.length];
                    for (int i = 0; i < argb.length; i++) {       // ARGB -> RGBA bytes (LE int)
                        int q = argb[i];
                        out[i] = ((q & 0xFF000000)) | ((q & 0xFF) << 16) | (q & 0xFF00) | ((q >> 16) & 0xFF);
                    }
                    published = out;
                    rasterSeq++;
                } catch (Throwable t) { Client.log("prism menu raster failed: " + t); }
            }
            try { Thread.sleep(20); } catch (InterruptedException e) { break; }
        }
    }

    private void raster(BufferedImage img) {
        Graphics2D g = img.createGraphics();
        g.setComposite(AlphaComposite.Clear); g.fillRect(0, 0, W, H);
        g.setComposite(AlphaComposite.SrcOver);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        g.setColor(new Color(16, 17, 26, 242));
        g.fillRoundRect(0, 0, W, H, 22, 22);
        g.setColor(new Color(124, 131, 255));
        g.fillRoundRect(0, 0, W, 8, 8, 8);

        g.setColor(Color.WHITE);
        g.setFont(new Font("Segoe UI", Font.BOLD, 22));
        g.drawString("prism ESP", 18, 42);

        for (int i = 0; i < ROWS; i++) {
            int y = 78 + i * 40;
            if (i == cursor) {
                g.setColor(new Color(124, 131, 255, 55));
                g.fillRoundRect(10, y - 22, W - 20, 32, 10, 10);
                g.setColor(new Color(124, 131, 255));
                g.fillRoundRect(10, y - 22, 4, 32, 4, 4);
            }
            g.setColor(i == cursor ? Color.WHITE : new Color(196, 201, 220));
            g.setFont(new Font("Segoe UI", Font.PLAIN, 16));
            g.drawString(row(i), 24, y);
        }
        g.setColor(new Color(120, 126, 150));
        g.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        g.drawString("PERIOD close    UP/DN move    L/R change", 18, H - 14);
        g.dispose();
    }
}
