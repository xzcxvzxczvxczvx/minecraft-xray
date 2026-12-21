package prism;

import java.util.HashMap;
import java.util.Map;

// In-frame prism command line (multiplayer-safe: never touches MC chat). Opened
// with PERIOD; type a command, ENTER runs it, ESC/PERIOD closes. While open we
// release movement keys + force-close screens each frame (GameAccess.suppress)
// so typing doesn't walk the player or open inventory. Text via Text.java.
public class Console {
    private final Config cfg;
    private final Runnable onOreChange;

    private static final int K_OPEN = 46, K_ENTER = 257, K_ESC = 256, K_BACK = 259, K_SPACE = 32, K_MINUS = 45;
    private boolean open;
    private final StringBuilder line = new StringBuilder();
    private String msg = "type HELP";
    private final Map<Integer, Boolean> prev = new HashMap<>();

    public Console(Config cfg, Runnable onOreChange) { this.cfg = cfg; this.onOreChange = onOreChange; }

    private boolean edge(GameAccess ga, int key) {
        boolean now = ga.keyDown(key), was = prev.getOrDefault(key, false);
        prev.put(key, now);
        return now && !was;
    }

    public void update(GameAccess ga) {
        if (edge(ga, K_OPEN)) { open = !open; if (open) { line.setLength(0); ga.suppressGameInput(); } return; }
        if (!open) return;
        ga.suppressGameInput();                         // hold player still while typing
        if (edge(ga, K_ESC)) { open = false; return; }
        if (edge(ga, K_ENTER)) { run(line.toString()); line.setLength(0); return; }
        if (edge(ga, K_BACK) && line.length() > 0) line.setLength(line.length() - 1);
        if (edge(ga, K_SPACE)) line.append(' ');
        if (edge(ga, K_MINUS)) line.append('-');
        for (int k = 65; k <= 90; k++) if (edge(ga, k)) line.append((char) ('a' + (k - 65))); // A-Z
        for (int k = 48; k <= 57; k++) if (edge(ga, k)) line.append((char) ('0' + (k - 48))); // 0-9
    }

    private void run(String raw) {
        String[] t = raw.trim().toLowerCase().split("\\s+");
        if (t.length == 0 || t[0].isEmpty()) { msg = ""; return; }
        try {
            switch (t[0]) {
                case "help" -> msg = "BOXES MINIMAP BOB ORES RANGE MAX RESCAN ON/OFF";
                case "boxes"   -> { cfg.boxes = onoff(t); msg = "boxes " + s(cfg.boxes); }
                case "minimap" -> { cfg.minimap = onoff(t); msg = "minimap " + s(cfg.minimap); }
                case "bob"     -> { cfg.bob = onoff(t); msg = "bob " + s(cfg.bob); }
                case "range"   -> { cfg.chunkRadius = clamp(intArg(t), 1, 12); msg = "range " + (cfg.chunkRadius*16); }
                case "max"     -> { cfg.maxOres = clamp(intArg(t), 500, 40000); msg = "max " + cfg.maxOres; }
                case "rescan"  -> { cfg.espIntervalMs = clamp(intArg(t), 250, 5000); msg = "rescan " + cfg.espIntervalMs; }
                case "ores"    -> { setOres(t); msg = "ores " + raw.substring(4).trim(); }
                case "close"   -> open = false;
                default -> msg = "? " + t[0];
            }
        } catch (Exception e) { msg = "bad args"; }
    }

    private void setOres(String[] t) {
        if (t.length < 2) return;
        cfg.oreList = switch (t[1]) {
            case "diamond" -> new String[]{"diamond"};
            case "valuable" -> new String[]{"diamond","emerald","gold","lapis","debris"};
            case "all" -> new String[0];
            default -> java.util.Arrays.copyOfRange(t, 1, t.length);   // explicit list
        };
        if (onOreChange != null) onOreChange.run();
    }

    private static boolean onoff(String[] t) { return t.length < 2 || !t[1].equals("off"); }
    private static int intArg(String[] t) { return Integer.parseInt(t[1]); }
    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    private static String s(boolean b) { return b ? "on" : "off"; }

    public int emit(float[] buf, int v, float aspX) {
        if (!open) return v;
        float x = -0.95f, px = 0.016f;
        v = Text.draw(buf, v, "PRISM " + msg, x, -0.80f, px, aspX, 0.5f, 0.8f, 1f);
        v = Text.draw(buf, v, "> " + line + "_", x, -0.88f, px, aspX, 1f, 1f, 0.5f);
        return v;
    }
}
