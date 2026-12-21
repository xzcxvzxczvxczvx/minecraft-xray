package prism;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

// The in-game settings menu: STATE + INPUT + a smooth Java2D-rendered panel.
//
// Input is read straight from GLFW (org.lwjgl.glfw.GLFW is a library -> same names on
// vanilla and Lunar), polled on the render thread. The panel is rasterised with AWT
// (anti-aliased TTF, supersampled) on a BACKGROUND daemon thread; the render thread
// only uploads the latest image as ONE texture via GlBridge.uploadPanel, which
// gl_overlay.cpp blits in-frame. Client-agnostic (no obfuscated MC calls).
//
// EXTENSIBILITY: each setting is ONE Item{label, value, adjust} in build() below.
// To add a feature, add a field to Config and one Item line here -- nothing else.
public class HudMenu {
    private static final int K_MENU = 46, K_UP = 265, K_DOWN = 264, K_LEFT = 263, K_RIGHT = 262;
    private static final int GLFW_PRESS = 1;

    // one menu row: a label, a function to render its current value, and an adjust handler.
    private static final class Item {
        final String label; final Supplier<String> value; final IntConsumer adjust;
        Item(String label, Supplier<String> value, IntConsumer adjust) {
            this.label = label; this.value = value; this.adjust = adjust;
        }
    }

    private static final int W = 248, ROW_H = 30, ROW_TOP = 58, PAD = 16;

    private final Config cfg;
    private final List<Item> items = new ArrayList<>();
    private final int H;
    private boolean open;        // starts closed; PERIOD opens it
    private int cursor;
    private final Map<Integer, Boolean> prev = new HashMap<>();

    // GLFW reflection
    private Method mGetKey, mGetCtx, mGetFbSize;
    private boolean inputResolved;

    // background raster handoff (array identity = "new image ready", race-free)
    private volatile boolean running = true, needRaster = true;
    private volatile int[] published;
    private int[] lastUploaded;
    private boolean wasOpen;
    private Thread worker;

    public HudMenu(Config cfg) {
        this.cfg = cfg;
        build();
        this.H = ROW_TOP + items.size() * ROW_H + PAD;
    }

    // Ore filter options the "Ores" row cycles through: {label, comma-token filter}.
    // "" filter = every ore. Tokens are lowercase substrings matched in World.wanted().
    // Presets first, then each individual ore (so you can show just one type).
    private static final String[][] ORE_OPTS = {
        {"All",      ""},
        {"Valuable", "diamond,emerald,gold,lapis,debris"},
        {"Diamond",  "diamond"},
        {"Emerald",  "emerald"},
        {"Gold",     "gold"},
        {"Iron",     "iron"},
        {"Redstone", "redstone"},
        {"Lapis",    "lapis"},
        {"Copper",   "copper"},
        {"Coal",     "coal"},
        {"Quartz",   "quartz"},
        {"Debris",   "debris"},
    };
    private int oreIdx = 1;   // default = Valuable (matches Config default)

    // ===== the menu definition: add a setting = add one Item =====
    private void build() {
        items.add(new Item("Boxes",     () -> onoff(cfg.boxes),   d -> cfg.boxes = !cfg.boxes));
        items.add(new Item("Minimap",   () -> onoff(cfg.minimap), d -> cfg.minimap = !cfg.minimap));
        items.add(new Item("Ores",      () -> ORE_OPTS[oreIdx][0], this::cycleOre));
        items.add(new Item("Zoom",      () -> cfg.radarRange + " blk",
                                        d -> cfg.radarRange = clamp(cfg.radarRange + d * 16, 16, 512)));
        items.add(new Item("Scan",      () -> (cfg.chunkRadius * 16) + " blk",
                                        d -> cfg.chunkRadius = clamp(cfg.chunkRadius + d, 1, 16)));
        items.add(new Item("Rescan",    () -> cfg.espIntervalMs + " ms",
                                        d -> cfg.espIntervalMs = clamp(cfg.espIntervalMs + d * 250, 250, 5000)));
        syncOreIdx();
    }

    // point oreIdx at whichever option matches the current cfg.oreList (so the row
    // shows the right label after a config.txt override), else leave the default.
    private void syncOreIdx() {
        String cur = String.join(",", cfg.oreList);
        for (int i = 0; i < ORE_OPTS.length; i++) if (ORE_OPTS[i][1].equals(cur)) { oreIdx = i; return; }
    }

    // cycle the ore filter and tell Boxes to rebuild its ore set (oreEpoch bump).
    private void cycleOre(int d) {
        int n = ORE_OPTS.length;
        oreIdx = ((oreIdx + d) % n + n) % n;
        String f = ORE_OPTS[oreIdx][1];
        cfg.oreList = f.isEmpty() ? new String[0] : f.split(",");
        cfg.oreEpoch++;
    }
    private static String onoff(boolean b) { return b ? "ON" : "OFF"; }
    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : v > hi ? hi : v; }

    public void stop() {
        running = false;
        try { GlBridge.uploadPanel(null, 0, 0, 0, 0, 0, 0, false); } catch (Throwable ignore) {}
    }

    // ===== per-frame entry (render thread) =====
    public void frame(ClassLoader gl) {
        if (worker == null) startWorker();
        if (!inputResolved) resolveInput(gl);
        handleInput();
        upload();
    }

    private void startWorker() {
        worker = new Thread(this::rasterLoop, "prism-menu-raster");
        worker.setDaemon(true);
        worker.start();
    }

    private void handleInput() {
        if (edge(K_MENU)) { open = !open; needRaster = true; }
        if (!open) return;
        int n = items.size();
        if (edge(K_UP))   { cursor = (cursor + n - 1) % n; needRaster = true; }
        if (edge(K_DOWN)) { cursor = (cursor + 1) % n; needRaster = true; }
        if (edge(K_LEFT))  { items.get(cursor).adjust.accept(-1); needRaster = true; }
        if (edge(K_RIGHT)) { items.get(cursor).adjust.accept(+1); needRaster = true; }
    }

    private boolean edge(int key) {
        boolean now = down(key), was = prev.getOrDefault(key, false);
        prev.put(key, now);
        return now && !was;
    }
    private boolean down(int key) {
        try {
            if (mGetKey == null || mGetCtx == null) return false;
            long win = ((Number) mGetCtx.invoke(null)).longValue();
            if (win == 0) return false;
            return ((Number) mGetKey.invoke(null, win, key)).intValue() == GLFW_PRESS;
        } catch (Throwable t) { return false; }
    }

    private void resolveInput(ClassLoader gl) {
        inputResolved = true;
        try {
            Class<?> glfw = Class.forName("org.lwjgl.glfw.GLFW", false, gl);
            mGetCtx = glfw.getMethod("glfwGetCurrentContext");
            mGetKey = glfw.getMethod("glfwGetKey", long.class, int.class);
            mGetFbSize = glfw.getMethod("glfwGetFramebufferSize", long.class, int[].class, int[].class);
            Log.info("HudMenu: GLFW input ready");
        } catch (Throwable t) { Log.warn("HudMenu: GLFW input unavailable: " + t); }
    }

    // ===== upload (render thread) -> gl_overlay blits it =====
    private void upload() {
        if (!open) {
            if (wasOpen) { GlBridge.uploadPanel(null, 0, 0, 0, 0, 0, 0, false); wasOpen = false; lastUploaded = null; }
            return;
        }
        wasOpen = true;
        int[] p = published;
        if (p == null || p == lastUploaded) return;   // same image already up -> skip
        int[] fb = framebuffer();
        int fbW = fb[0], fbH = fb[1];
        float x0 = -0.97f, y1 = 0.95f;
        float x1 = x0 + (W / (float) fbW) * 2f;
        float y0 = y1 - (H / (float) fbH) * 2f;
        GlBridge.uploadPanel(p, W, H, x0, y0, x1, y1, true);
        lastUploaded = p;
    }

    private int[] framebuffer() {
        try {
            long win = ((Number) mGetCtx.invoke(null)).longValue();
            int[] w = new int[1], h = new int[1];
            mGetFbSize.invoke(null, win, w, h);
            if (w[0] > 0 && h[0] > 0) return new int[]{ w[0], h[0] };
        } catch (Throwable ignore) {}
        return new int[]{ 1920, 1080 };
    }

    // ===== background raster (supersampled) =====
    private static final int SS = 3;

    private void rasterLoop() {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
        while (running) {
            if (needRaster) {
                needRaster = false;
                try {
                    raster(img);
                    int[] argb = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
                    int[] out = new int[argb.length];
                    for (int i = 0; i < argb.length; i++) {
                        int q = argb[i];
                        out[i] = (q & 0xFF000000) | ((q & 0xFF) << 16) | (q & 0xFF00) | ((q >> 16) & 0xFF);
                    }
                    published = out;   // new array reference = "new image" to upload()
                } catch (Throwable t) { Log.error("menu raster failed", t); }
            }
            try { Thread.sleep(30); } catch (InterruptedException e) { break; }
        }
    }

    private void raster(BufferedImage img) {
        BufferedImage big = new BufferedImage(W * SS, H * SS, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = big.createGraphics();
        g.scale(SS, SS);
        g.setComposite(AlphaComposite.Clear); g.fillRect(0, 0, W, H);
        g.setComposite(AlphaComposite.SrcOver);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_GASP);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

        g.setColor(new Color(15, 16, 25, 240));
        g.fillRoundRect(0, 0, W, H, 18, 18);
        g.setColor(new Color(124, 131, 255));
        g.fillRoundRect(0, 0, W, 36, 14, 14);
        g.fillRect(0, 22, W, 14);
        g.setColor(new Color(18, 19, 28));
        g.setFont(new Font("Segoe UI", Font.BOLD, 17));
        g.drawString("prism", 16, 25);
        g.setFont(new Font("Segoe UI", Font.PLAIN, 11));
        g.drawString("settings", 64, 24);

        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            int y = ROW_TOP + i * ROW_H;
            boolean sel = (i == cursor);
            if (sel) {
                g.setColor(new Color(124, 131, 255, 48));
                g.fillRoundRect(8, y - 19, W - 16, 26, 8, 8);
                g.setColor(new Color(124, 131, 255));
                g.fillRoundRect(8, y - 19, 3, 26, 3, 3);
            }
            g.setColor(sel ? Color.WHITE : new Color(183, 188, 212));
            g.setFont(new Font("Segoe UI", Font.PLAIN, 14));
            g.drawString(it.label, 18, y);
            String v = it.value.get();
            boolean on = v.equals("ON");
            g.setColor(v.equals("OFF") ? new Color(138, 143, 168) : on ? new Color(124, 224, 160) : new Color(224, 228, 244));
            FontMetrics fm = g.getFontMetrics();
            g.drawString(v, W - 18 - fm.stringWidth(v), y);
        }
        g.setColor(new Color(110, 115, 140));
        g.setFont(new Font("Segoe UI", Font.PLAIN, 10));
        g.drawString("PERIOD toggle    UP/DN move    L/R change", 16, H - 12);
        g.dispose();

        Graphics2D d = img.createGraphics();
        d.setComposite(AlphaComposite.Src);
        d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        d.drawImage(big, 0, 0, W, H, null);
        d.dispose();
    }
}
