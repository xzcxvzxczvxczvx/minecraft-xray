package prism;

import java.util.List;

// Phase 1e capstone -- the integrated auto-miner: X-ray finds the nearest ore, A* walks
// to its column, then we dig STRAIGHT DOWN to it and mine it. Composes the whole stack
// (World scan + Pathfinder + Navigator + Miner), all motion through the Humanizer. This
// is the "strip-mine to the diamond" loop; full A* tunnel-pathing to arbitrary buried
// blocks (mining-move neighbours) is the next step up. Dig-down can drop the player into
// caves/lava -> own-server controlled use only.
public class AutoMiner {
    private final GameAccess ga;
    private final World world;            // dedicated ore-scan instance (off the box-scan thread)
    private final Pathfinder pf;
    private final Navigator nav;
    private final Miner miner;
    private final Mappings m; private final ClassLoader loader;
    private final Humanizer hz;
    private volatile boolean running = true;

    public AutoMiner(Humanizer hz, Mappings m, ClassLoader loader) throws Exception {
        this.m = m; this.loader = loader; this.hz = hz;
        this.ga = new GameAccess(m, loader);
        this.world = new World(m, loader, new String[0]);   // all ores
        this.pf = new Pathfinder(m, loader);
        this.nav = new Navigator(hz, m, loader);
        this.miner = new Miner(hz, m, loader);
    }

    public void stop() { running = false; nav.stop(); miner.stop(); }

    /** Nearest ANY ore (back-compat wrapper). */
    public boolean mineNearest(int scanR, int maxSeconds) { return mineOne(null, scanR, maxSeconds) == 1; }

    // Mine the nearest ore matching `filter` (null/empty = any). Returns 0 = none in range,
    // 1 = mined, -1 = found but couldn't reach/break it.
    public int mineOne(String[] filter, int scanR, int maxSeconds) {
        try {
            Object player = ga.localPlayer();
            ga.setFlying(player, false);   // creative flight off -> gravity works for dig-down/fall
            double[] p = ga.positionOf(player);
            int px = (int)Math.floor(p[0]), py = (int)Math.floor(p[1]), pz = (int)Math.floor(p[2]);

            World scanW = (filter == null || filter.length == 0) ? world : worldFor(filter);
            // FULL-COLUMN chunk scan (all Y), not a shallow +-scanR cube: deep ores (diamond y<16,
            // gold y<32, redstone y<16) live far below the player's y~60 band and a cube misses them.
            int chunkR = Math.max(3, scanR / 16 + 1);
            List<int[]> ores = scanW.scanAround(px, pz, chunkR);
            if (ores.isEmpty()) return 0;
            int[] tgt = null; double best = Double.MAX_VALUE;
            for (int[] o : ores) {
                double d = Math.pow(o[0]-p[0],2) + Math.pow(o[1]-p[1],2) + Math.pow(o[2]-p[2],2);
                if (d < best) { best = d; tgt = o; }
            }
            int ox = tgt[0], oy = tgt[1], oz = tgt[2];
            Client.log(String.format("prism automine: %d match in range; nearest [%d,%d,%d] dist=%.1f",
                    ores.size(), ox, oy, oz, Math.sqrt(best)));

            // PHASE A -- lenient SURFACE walk to the ore's column (SKIP if the ore is already within reach;
            // no point walking when we can break it from here). The strict mining-follow oscillates on long
            // horizontal routes (bails the whole path on one off-leg then re-plans the same route); the
            // lenient nav.followPath (skip-and-continue, validated on the 32-wp route) handles the long
            // horizontal reliably. Walk-only A* to a standable cell at the ore's XZ at/above its level.
            if (Math.sqrt(best) > REACH) {
                int surfY = pf.groundSolid(ox, oz, py + 8, oy);   // real ground, skip tree canopy
                if (surfY < 0) surfY = py;
                // walk to the ore column; if a leg leaves us stuck in a (self-dug) pit and not closer to
                // the column, pillar OUT and retry -- this is the self-extraction that unblocks Phase A.
                for (int attempt = 0; attempt < 3 && running; attempt++) {
                    double[] qa = ga.positionOf(ga.localPlayer());
                    double colDist = Math.hypot(ox + 0.5 - qa[0], oz + 0.5 - qa[2]);
                    if (colDist <= 1.6) break;                                  // reached the column XZ
                    List<int[]> approach = pf.find((int)Math.floor(qa[0]), (int)Math.floor(qa[1]), (int)Math.floor(qa[2]), ox, surfY, oz, 20000, 2.0);
                    if (approach != null && approach.size() > 1) {
                        Client.log(String.format("prism automine: surface approach %d wp to column [%d,%d,%d] (try %d)", approach.size(), ox, surfY, oz, attempt + 1));
                        nav.followPath(approach, 8);
                    }
                    double[] qb = ga.positionOf(ga.localPlayer());
                    double moved = Math.hypot(qb[0] - qa[0], qb[2] - qa[2]);
                    // pillar out ONLY when wedged in a PIT (player below the column ground): pillaring up
                    // when already ABOVE the surface (on a hill/tree) just climbs further from the ground.
                    boolean inPit = qb[1] < surfY - 1;
                    if (moved < 1.0 && Math.hypot(ox + 0.5 - qb[0], oz + 0.5 - qb[2]) > 4.0 && inPit) {
                        Client.log("prism automine: Phase A wedged in pit -> pillar-recover");
                        nav.pillarUp(2, 8);                                     // climb out of the pit, retry the walk
                    } else if (moved < 1.0) break;                             // can't get closer by walking -> proceed
                }
            }
            // PHASE B -- decompose (per the 2D-surface/1D-vertical insight): if Phase A delivered us to
            // the ore's X,Z COLUMN, dig straight DOWN (pure 1D, deterministic) rather than 3D-diagonal
            // tunnelling (which oscillates). Otherwise fall back to the A*-mining tunnel for the offset case.
            double[] qp = ga.positionOf(ga.localPlayer());
            if (Math.hypot(ox + 0.5 - qp[0], oz + 0.5 - qp[2]) <= 2.5)
                return verticalDig(ox, oy, oz, maxSeconds);
            return tunnelTo(ox, oy, oz, maxSeconds);
        } catch (Throwable t) { Client.log("prism automine threw: " + t); return -1; }
    }

    // Tunnel to the ore the way Baritone does: A*-that-mines plans a route to a cell ADJACENT to the
    // ore (goalTol so we stop next to it, never inside it), followPathMining breaks the 1x2 per leg and
    // walks/falls in (closed-loop guards). Re-plan from the REAL position each round: cost-backoff hands
    // back a partial path toward deep ore, and a drift/block bails the leg so we re-route from where we
    // actually ended up. Finally mine the ore block itself from the adjacent stand.
    private int tunnelTo(int ox, int oy, int oz, int maxSeconds) throws Exception {
        long dl = System.currentTimeMillis() + maxSeconds * 1000L;
        int noProgress = 0; double bestDist = Double.MAX_VALUE; boolean reached = false;
        while (running && System.currentTimeMillis() < dl) {
            double[] q = ga.positionOf(ga.localPlayer());
            int sx = (int)Math.floor(q[0]), sy = (int)Math.floor(q[1]), sz = (int)Math.floor(q[2]);
            double dist = Math.sqrt(Math.pow(ox-q[0],2)+Math.pow(oy-q[1],2)+Math.pow(oz-q[2],2));
            // REACH-BASED stop: as soon as the ore is within break reach, stop tunnelling and break it
            // by COORDINATE. A coordinate break doesn't need line of sight (the server breaks by coord
            // within reach, even through a block of dirt), so we don't require the exact adjacent cell
            // NOR a clear eye-line -- that cramped/occluded final approach is what oscillated.
            if (dist <= REACH) { reached = true; break; }
            int budget = (int)Math.max(1, (dl - System.currentTimeMillis()) / 1000);
            List<int[]> path = pf.findMining(sx, sy, sz, ox, oy, oz, 20000, 1.7);
            if (path == null || path.size() < 2) { Client.log("prism automine: no tunnel from [" + sx + "," + sy + "," + sz + "]"); break; }
            Client.log(String.format("prism automine: tunnel plan %d legs from [%d,%d,%d] dist=%.1f", path.size(), sx, sy, sz, dist));
            followPathMining(path, Math.min(budget, 30));
            double[] a = ga.positionOf(ga.localPlayer());
            double nd = Math.sqrt(Math.pow(ox-a[0],2)+Math.pow(oy-a[1],2)+Math.pow(oz-a[2],2));
            // stuck = no NEW best distance for several re-plans (best-based so dist jitter can't reset it,
            // which was letting the final-approach oscillation loop forever near a cramped buried ore).
            if (nd < bestDist - 0.5) { bestDist = nd; noProgress = 0; }
            else if (++noProgress >= 5) { Client.log("prism automine: tunnel stuck near dist " + (int)nd); break; }
        }
        // Only claim the ore if we actually got within reach -- otherwise isAir() on a far/unloaded
        // target reads "air" and falsely reports success. Out of reach => found-but-unreachable.
        if (!reached) { Client.log("prism automine: never reached ore [" + ox + "," + oy + "," + oz + "]"); return -1; }
        miner.breakBlock(ox, oy, oz, 25);   // coordinate break from wherever we stopped (within reach)
        return world.isAir(ox, oy, oz) ? 1 : -1;
    }

    // Pure 1D vertical dig: stand on the ore's X,Z column and mine straight DOWN until the ore is within
    // reach, then coordinate-break it. Re-centre on the column before each break (a fall can land us a bit
    // off, and mining the block under the WRONG spot is what stalls 3D tunnelling). Deterministic, no
    // diagonal pathing. Own-server creative: no fall damage, so dropping into the freshly-mined cell is free.
    private int verticalDig(int ox, int oy, int oz, int maxSeconds) throws Exception {
        long dl = System.currentTimeMillis() + maxSeconds * 1000L;
        int stuck = 0;
        while (running && System.currentTimeMillis() < dl) {
            double[] q = ga.positionOf(ga.localPlayer());
            int fy = (int) Math.floor(q[1]);
            double dist = Math.sqrt(Math.pow(ox - q[0], 2) + Math.pow(oy - q[1], 2) + Math.pow(oz - q[2], 2));
            if (dist <= REACH) { miner.breakBlock(ox, oy, oz, 25); return world.isAir(ox, oy, oz) ? 1 : -1; }
            // re-centre on the column so we mine the block DIRECTLY under us (else the break misses and we hang)
            if (Math.hypot(ox + 0.5 - q[0], oz + 0.5 - q[2]) > 0.6) { nav.walkTo(ox + 0.5, oz + 0.5, 0.45, 4); continue; }
            int by = fy - 1;
            if (by <= oy) { miner.breakBlock(ox, oy, oz, 25); return world.isAir(ox, oy, oz) ? 1 : -1; }
            if (!mineIfSolid(ox, by, oz)) return -1;                  // liquid/unbreakable -> stop (safety)
            for (int t = 0; t < 15 && running; t++) {                // wait for the fall
                if ((int) Math.floor(ga.positionOf(ga.localPlayer())[1]) < fy) break;
                Thread.sleep(100);
            }
            if ((int) Math.floor(ga.positionOf(ga.localPlayer())[1]) >= fy) {
                if (++stuck >= 4) { Client.log("prism automine: vertical dig stuck at y" + fy); return -1; }
            } else stuck = 0;
        }
        return -1;
    }

    // cache one ore-scan World per filter signature (constructing one resolves reflection)
    private final java.util.Map<String,World> worldCache = new java.util.HashMap<>();
    private World worldFor(String[] filter) throws Exception {
        String key = String.join(",", filter);
        World w = worldCache.get(key);
        if (w == null) { w = new World(m, loader, filter); worldCache.put(key, w); }
        return w;
    }

    // Follow an A* (possibly tunneling) path: for each leg, break the blocks the next cell
    // needs (feet + head, plus head-clearance when stepping up), then walk/fall into it. No
    // long unguided walks or surface centering -> the path IS the route, robust on any terrain.
    private boolean followPathMining(java.util.List<int[]> path, int maxSeconds) throws Exception {
        long deadline = System.currentTimeMillis() + maxSeconds * 1000L;
        // Baritone-style position RE-SYNC: don't bail the whole path when the player drifts off the
        // expected cell. Each tick, find which path node the player is ACTUALLY on (highest index within
        // tolerance -> also catches forward jumps after a fall), and execute the leg from THERE. Only
        // re-plan on a genuine failure: a single leg stuck too long, or a needed block we cannot break.
        int legActive = -1, legTicks = 0;
        while (running && System.currentTimeMillis() < deadline) {
            double[] q = ga.positionOf(ga.localPlayer());
            int here = nearestNodeIndex(path, q);
            if (here < 0) { Client.log("prism automine: off all path nodes -> re-plan"); return false; }
            if (here >= path.size() - 1) return true;                      // reached the final node
            int next = here + 1;
            int[] cur = path.get(here), nx = path.get(next);
            // per-LEG stuck timeout (only this leg re-plans, not the whole path on minor drift)
            if (next == legActive) { if (++legTicks > 18) { Client.log("prism automine: leg " + next + " stuck -> re-plan"); return false; } }
            else { legActive = next; legTicks = 0; }
            // clear blocks needed to occupy `nx` (a block we can't break = real failure -> re-plan)
            if (!mineIfSolid(nx[0], nx[1], nx[2])) return false;           // feet
            if (!mineIfSolid(nx[0], nx[1] + 1, nx[2])) return false;       // head
            if (nx[1] > cur[1] && !mineIfSolid(cur[0], cur[1] + 2, cur[2])) return false; // step-up head clearance
            // move into it: same XZ = straight-down (fall in after the break); else walk the short leg
            boolean straightDown = (nx[0] == cur[0] && nx[2] == cur[2] && nx[1] < cur[1]);
            if (!straightDown) nav.walkTo(nx[0] + 0.5, nx[2] + 0.5, 0.6, 4);
            else Thread.sleep(150);                                        // let the fall start
            Thread.sleep(80);                                             // brief settle, then re-sync
        }
        return false;   // deadline/abort before reaching the final node -> let the caller re-plan
    }

    // Index of the path node the player is currently on -- highest index within tolerance, so a fall
    // down a shaft snaps us FORWARD to where we landed rather than re-walking. -1 if off all nodes.
    private int nearestNodeIndex(java.util.List<int[]> path, double[] q) {
        int best = -1; int fy = (int) Math.floor(q[1]);
        for (int i = 0; i < path.size(); i++) {
            int[] n = path.get(i);
            if (Math.hypot(n[0] + 0.5 - q[0], n[2] + 0.5 - q[2]) <= 1.4 && Math.abs(n[1] - fy) <= 1) best = i;
        }
        return best;
    }

    private boolean mineIfSolid(int x, int y, int z) throws Exception {
        if (world.isAir(x, y, z)) return true;
        // avoidBreaking (Baritone-style): never break a block TOUCHING a liquid -- breaking it would
        // flood the tunnel with water or release lava onto us. Bail this leg so the caller re-routes.
        if (touchesLiquid(x, y, z)) { Client.log("prism automine: avoid breaking [" + x + "," + y + "," + z + "] (liquid adjacent)"); return false; }
        // coordinate break (no aim/hold) -> can't miss onto the wrong block; needs us within reach,
        // which we are (these are the feet/head cells right at the next leg).
        if (!miner.breakBlock(x, y, z, 25)) { Client.log("prism automine: stuck breaking [" + x + "," + y + "," + z + "]"); return false; }
        return true;
    }

    private static final double REACH = 4.3;   // ~ vanilla block-break reach (blocks)
    private static final double EYE = 1.62;

    // Clear eye-line from the player to the ore: step along the ray from the eye to the ore centre and
    // require every block it passes through to be air, EXCEPT the ore block itself (we're about to break
    // that). If clear, destroyBlock by coordinate will land; if not, keep tunnelling. Coarse DDA sampling.
    private boolean hasLineOfSight(double[] feet, int ox, int oy, int oz) throws Exception {
        double ex = feet[0], ey = feet[1] + EYE, ez = feet[2];
        double tx = ox + 0.5, ty = oy + 0.5, tz = oz + 0.5;
        double dx = tx - ex, dy = ty - ey, dz = tz - ez;
        double len = Math.sqrt(dx*dx + dy*dy + dz*dz);
        int steps = (int)Math.ceil(len * 4);            // ~4 samples/block
        for (int i = 1; i < steps; i++) {
            double f = i / (double) steps;
            int bx = (int)Math.floor(ex + dx*f), by = (int)Math.floor(ey + dy*f), bz = (int)Math.floor(ez + dz*f);
            if (bx == ox && by == oy && bz == oz) continue;   // the ore itself is allowed to be solid
            if (!world.isAir(bx, by, bz)) return false;
        }
        return true;
    }

    // true if (x,y,z) or any of its 6 neighbours is water/lava (the block faces a liquid)
    private boolean touchesLiquid(int x, int y, int z) throws Exception {
        return world.isLiquid(x, y, z)
            || world.isLiquid(x+1, y, z) || world.isLiquid(x-1, y, z)
            || world.isLiquid(x, y+1, z) || world.isLiquid(x, y-1, z)
            || world.isLiquid(x, y, z+1) || world.isLiquid(x, y, z-1);
    }

    // ---- gated proof: single nearest-ore mine ----
    public void selfTest(int scanR) {
        Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < 200; i++) { try { ga.localPlayer(); break; } catch (Throwable e) { Thread.sleep(100); } }
                Client.log("prism automine selftest: starting (scanR=" + scanR + ")");
                long t0 = System.currentTimeMillis();
                boolean ok = mineNearest(scanR, 90);
                Client.log(String.format("prism automine selftest: %s in %.1fs", ok ? "SUCCESS" : "FAILED",
                        (System.currentTimeMillis() - t0) / 1000.0));
            } catch (Throwable e) { Client.log("prism automine selftest threw: " + e); }
        }, "prism-automine-selftest");
        t.setDaemon(true); t.start();
    }

    // ---- ore census: full-column scan per type around the player; logs count + nearest.
    // Proves which ores actually exist nearby (vs the old shallow-cube "no ore" false negatives).
    private static final String[] CENSUS_TYPES = { "coal","iron","copper","redstone","gold","lapis","diamond","emerald","debris" };
    public void census(int chunkR) {
        Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < 200; i++) { try { ga.localPlayer(); break; } catch (Throwable e) { Thread.sleep(100); } }
                double[] p = ga.positionOf(ga.localPlayer());
                int px = (int)Math.floor(p[0]), pz = (int)Math.floor(p[2]);
                Client.log(String.format("=== ORE CENSUS (full-column, chunkR=%d) at [%.0f,%.0f,%.0f] ===", chunkR, p[0], p[1], p[2]));
                for (String type : CENSUS_TYPES) {
                    World w = worldFor(new String[]{ type });
                    List<int[]> ores = w.scanAround(px, pz, chunkR);
                    if (ores.isEmpty()) { Client.log(String.format("  %-9s: 0 found", type)); continue; }
                    int[] near = null; double best = Double.MAX_VALUE; int minY = 999, maxY = -999;
                    for (int[] o : ores) {
                        double d = Math.pow(o[0]-p[0],2)+Math.pow(o[1]-p[1],2)+Math.pow(o[2]-p[2],2);
                        if (d < best) { best = d; near = o; }
                        minY = Math.min(minY, o[1]); maxY = Math.max(maxY, o[1]);
                    }
                    Client.log(String.format("  %-9s: %d found, nearest [%d,%d,%d] dist=%.1f, yRange %d..%d",
                            type, ores.size(), near[0], near[1], near[2], Math.sqrt(best), minY, maxY));
                }
                Client.log("=== ORE CENSUS DONE ===");
            } catch (Throwable e) { Client.log("prism census threw: " + e); }
        }, "prism-census");
        t.setDaemon(true); t.start();
    }

    // gated proof: mine the nearest ore of a SPECIFIC type (e.g. diamond) -> tests deep dig directly
    public void selfTestOre(String ore, int scanR) {
        Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < 200; i++) { try { ga.localPlayer(); break; } catch (Throwable e) { Thread.sleep(100); } }
                Client.log("prism automine selftest: target=" + ore + " (scanR=" + scanR + ")");
                long t0 = System.currentTimeMillis();
                int r = mineOne(new String[]{ ore }, scanR, 150);
                Client.log(String.format("prism automine selftest: %s in %.1fs", r==1?"MINED "+ore : (r==0?"no "+ore+" in range":"FAILED"), (System.currentTimeMillis()-t0)/1000.0));
            } catch (Throwable e) { Client.log("prism automine selftest threw: " + e); }
        }, "prism-automine-ore");
        t.setDaemon(true); t.start();
    }

    // ---- 20-test campaign: different TARGET ore type + different ESP ore selection each run.
    // ONE injection (avoids hot-reload accumulation), loops n mines. cfg.oreList/oreEpoch drive
    // the live box-ESP selection so it changes per test too. Logs a per-test + summary tally.
    private static final String[] TARGETS = { "coal","iron","copper","redstone","gold","lapis","diamond","coal","iron","copper" };
    // named ESP presets matching the in-game Ores menu (All / Valuable / per-ore)
    private static final String[] ESP_NAMES = { "all","valuable","coal","copper","iron","redstone","gold","lapis","diamond","valuable" };
    private static final String[][] ESP_SELS = {
        {}, {"diamond","emerald","gold","debris"}, {"coal"}, {"copper"}, {"iron"},
        {"redstone"}, {"gold"}, {"lapis"}, {"diamond"}, {"diamond","emerald","gold","debris"}
    };
    public void campaign(Config cfg, int n, int scanR) {
        Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < 200; i++) { try { ga.localPlayer(); break; } catch (Throwable e) { Thread.sleep(100); } }
                Client.log("=== prism automine CAMPAIGN: " + n + " tests (scanR=" + scanR + ") ===");
                int mined = 0, noOre = 0, failed = 0;
                long c0 = System.currentTimeMillis();
                for (int i = 0; i < n && running; i++) {
                    String tgt = TARGETS[i % TARGETS.length];
                    String[] esp = ESP_SELS[i % ESP_SELS.length];
                    String espLbl = ESP_NAMES[i % ESP_NAMES.length];
                    if (cfg != null) { cfg.oreList = esp; cfg.oreEpoch++; }    // drive the live box-ESP selection
                    Client.log(String.format("--- test %d/%d: target=%s | ESP=%s ---", i + 1, n, tgt, espLbl));
                    long t0 = System.currentTimeMillis();
                    // deep ores (diamond/gold/redstone live <y30) need a long tunnel -> more time
                    int budget = (tgt.equals("diamond") || tgt.equals("gold") || tgt.equals("redstone")) ? 120 : 45;
                    int r = mineOne(new String[]{ tgt }, scanR, budget);
                    double secs = (System.currentTimeMillis() - t0) / 1000.0;
                    if (r == 1)      { mined++;  Client.log(String.format("    PASS: mined %s in %.1fs", tgt, secs)); }
                    else if (r == 0) { noOre++;  Client.log(String.format("    NO-ORE: no %s within %d (%.1fs)", tgt, scanR, secs)); }
                    else             { failed++; Client.log(String.format("    FAIL: %s found-but-unreachable/blocked (%.1fs)", tgt, secs)); }
                    Thread.sleep(500);
                }
                Client.log(String.format("=== CAMPAIGN DONE: %d mined, %d no-ore, %d failed of %d in %.1fs ===",
                        mined, noOre, failed, n, (System.currentTimeMillis() - c0) / 1000.0));
            } catch (Throwable e) { Client.log("prism automine campaign threw: " + e); }
        }, "prism-automine-campaign");
        t.setDaemon(true); t.start();
    }
}
