package prism;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

// prism settings. Defaults are baked in; an optional key=value file at
// C:\Users\user\prism\config.txt overrides them at startup so behaviour
// can change without a rebuild. The two ESP views are INDEPENDENT toggles
// (user decision 2026-06-20):
//   esp.minimap = on/off   IN-FRAME corner radar drawn via the GL hook -- shows
//                          in TRUE FULLSCREEN at any resolution (the fullscreen-
//                          safe minimap).
//   esp.boxes   = on/off   in-game GL boxes drawn inside the frame via the native
//                          render hook -- adapts to ANY window size incl. true
//                          fullscreen (drawn in MC's own framebuffer).
//   esp.minimap_window = on/off  the OLD detached, draggable radar WINDOW. Only
//                          visible when MC is windowed/borderless (a separate OS
//                          window can't cover exclusive fullscreen). Off by default.
public class Config {
    public boolean minimap = true;        // in-frame radar (GL hook)
    public boolean boxes   = true;        // in-game GL box ESP
    public boolean minimapWindow = false; // legacy detached radar window
    public boolean bob     = true;        // replicate MC view-bob so boxes stay locked with bobbing on
    // which ores to show (lowercase substrings); excludes coal so the view isn't
    // a wall of it (and coal-only sections get skipped -> faster scan). "all" = every ore.
    public String[] oreList = {"diamond","emerald","gold","lapis","debris"};
    public int maxOres = 4000;          // hard cap on rendered ores (nearest kept) -> FPS safety
    public boolean chunkScan = true;    // full-column chunk scan (deep ores from anywhere) vs cube
    public int    chunkRadius = 5;      // chunk scan: (2R+1)^2 chunks around player (the "Scan" range)
    public int    radarRange = 96;      // radar display range in blocks (the "Zoom"; independent of scan)
    public volatile int oreEpoch = 0;   // bumped when oreList changes -> Boxes rebuilds its World ore set
    public int    espRadius = 16;       // cube scan: horizontal half-extent
    public int    espRadiusY = 16;      // cube scan: vertical half-extent (thin slab = cheap wide range)
    public int    espIntervalMs = 750;  // rescan period
    public boolean controlTest = false; // run the humanizer self-test (turn+walk) once on inject
    public boolean navTest = false;     // run the navigator self-test (walk-to a coordinate) on inject
    public int navOffX = 14, navOffZ = 14; // nav self-test target offset from spawn (blocks)
    public boolean mineTest = false;    // run the miner self-test (dig the block below) on inject
    public boolean pathTest = false;    // run the A* pathfinder self-test (path+follow to a coord) on inject
    public boolean autoMineTest = false; // run the integrated auto-miner (find->path->dig->mine) on inject
    public String autoMineOre = "";     // if set, auto-miner targets this ore type (else nearest any)
    public int autoMineScan = 24;       // auto-miner ore scan radius (blocks)
    public boolean autoMineCampaign = false; // run the N-test auto-miner campaign (varied ore+ESP) on inject
    public int autoMineCampaignN = 20;  // number of campaign tests
    public boolean oreCensus = false;   // log a full-column per-type ore census on inject
    public int oreCensusChunkR = 6;     // census scan radius in chunks
    public boolean moveDiag = false;    // run the one-shot teleport diagnostic (prove player can be moved) on inject
    public boolean pillarTest = false;  // run the pillar-up self-extraction test (place blocks + climb) on inject
    public int pillarLevels = 2;        // how many blocks to pillar in the test
    public boolean goapTest = false;    // run the GOAP planner+agent on inject
    public String goapGoal = "iron:2,coal:1"; // GOAP goal (var:count pairs)

    static final Path FILE = Path.of("C:\\Users\\user\\prism\\config.txt");

    public static Config load() {
        Config c = new Config();
        try {
            if (Files.exists(FILE)) {
                Properties p = new Properties();
                try (var in = Files.newInputStream(FILE)) { p.load(in); }
                c.minimap       = boolProp(p, "esp.minimap", c.minimap);
                c.boxes         = boolProp(p, "esp.boxes", c.boxes);
                c.minimapWindow = boolProp(p, "esp.minimap_window", c.minimapWindow);
                c.bob           = boolProp(p, "esp.bob", c.bob);
                String ores = p.getProperty("esp.ores");
                if (ores != null) {
                    ores = ores.trim().toLowerCase();
                    c.oreList = ores.equals("all") ? new String[0] : ores.split("\\s*,\\s*");
                }
                c.maxOres       = intProp(p, "esp.max_ores", c.maxOres);
                c.chunkScan     = boolProp(p, "esp.chunk_scan", c.chunkScan);
                c.chunkRadius   = intProp(p, "esp.chunk_radius", c.chunkRadius);
                c.espRadius     = intProp(p, "esp.radius", c.espRadius);
                c.espRadiusY    = intProp(p, "esp.radius_y", c.espRadiusY);
                c.espIntervalMs = intProp(p, "esp.interval_ms", c.espIntervalMs);
                c.controlTest   = boolProp(p, "control.test", c.controlTest);
                c.navTest       = boolProp(p, "nav.test", c.navTest);
                c.navOffX       = intProp(p, "nav.off_x", c.navOffX);
                c.navOffZ       = intProp(p, "nav.off_z", c.navOffZ);
                c.mineTest      = boolProp(p, "mine.test", c.mineTest);
                c.pathTest      = boolProp(p, "path.test", c.pathTest);
                c.autoMineTest  = boolProp(p, "automine.test", c.autoMineTest);
                c.autoMineScan  = intProp(p, "automine.scan", c.autoMineScan);
                String ao = p.getProperty("automine.ore"); if (ao != null) c.autoMineOre = ao.trim();
                c.autoMineCampaign = boolProp(p, "automine.campaign", c.autoMineCampaign);
                c.autoMineCampaignN = intProp(p, "automine.campaign_n", c.autoMineCampaignN);
                c.oreCensus     = boolProp(p, "ore.census", c.oreCensus);
                c.oreCensusChunkR = intProp(p, "ore.census_chunkr", c.oreCensusChunkR);
                c.moveDiag      = boolProp(p, "move.diag", c.moveDiag);
                c.pillarTest    = boolProp(p, "pillar.test", c.pillarTest);
                c.pillarLevels  = intProp(p, "pillar.levels", c.pillarLevels);
                c.goapTest      = boolProp(p, "goap.test", c.goapTest);
                String gg = p.getProperty("goap.goal"); if (gg != null) c.goapGoal = gg.trim();
            }
        } catch (Throwable ignore) { /* fall back to defaults */ }
        return c;
    }

    private static boolean boolProp(Properties p, String k, boolean def) {
        String v = p.getProperty(k);
        if (v == null) return def;
        v = v.trim().toLowerCase();
        return v.equals("on") || v.equals("true") || v.equals("1") || v.equals("yes");
    }

    private static int intProp(Properties p, String k, int def) {
        try { String v = p.getProperty(k); return v == null ? def : Integer.parseInt(v.trim()); }
        catch (Throwable t) { return def; }
    }
}
