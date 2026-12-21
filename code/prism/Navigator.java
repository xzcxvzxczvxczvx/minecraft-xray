package prism;

// Phase 1e (first slice) -- "walk-to" navigation. Given a world XZ target, steer the
// player there by driving the HUMANIZER only (face the target, hold forward, auto-jump
// when stalled). NOT full A* obstacle avoidance yet: this is the direct-line walker that
// real pathing will sit on top of (A* picks waypoints; this walks between them). Every
// motion goes through Humanizer -> stays humanized + keeps the single choke point.
public class Navigator {
    private final Humanizer hz;
    private final GameAccess ga;
    private final Mappings m; private final ClassLoader loader;
    private volatile boolean running;

    // arrival tolerance + stall/jump tuning
    private static final double TOL = 1.2;          // blocks: "arrived"
    private static final double STALL = 0.03;       // blocks/tick of forward progress below which we're stuck
    private static final double FACE_BEFORE_MOVE = 35; // deg: only walk once roughly facing the target (stealth mode)

    // Steering mode (Baritone-style). PRECISE = own-server reliable: re-aim yaw EXACTLY at the
    // destination-cell centre every tick via ga.setRotation (no easing/jitter) so forward input
    // always heads dead at the cell line -> no drift, no mining the occluded block. HUMANIZED =
    // stealth/anti-cheat: route aim through hz.lookAt (eased + jittered) and gate walking on facing.
    // Teleport/glide is intentionally absent: confirmed 2026-06-22 the LocalPlayer tick overwrites
    // any setPos/position-field poke, so the only thing that moves the body is input+physics.
    private volatile boolean preciseAim = true;
    public void setPreciseAim(boolean on) { preciseAim = on; }

    public Navigator(Humanizer hz, Mappings m, ClassLoader loader) throws Exception {
        this.hz = hz;
        this.m = m; this.loader = loader;
        this.ga = new GameAccess(m, loader);
    }

    /** Walk to (tx,tz) with the default arrival tolerance. */
    public boolean walkTo(double tx, double tz, int maxSeconds) { return walkCore(tx, tz, TOL, maxSeconds); }
    /** Walk to (tx,tz) with an explicit arrival tolerance (e.g. tight-center over a column). */
    public boolean walkTo(double tx, double tz, double tol, int maxSeconds) { return walkCore(tx, tz, tol, maxSeconds); }

    /** Walk to (tx,tz). Blocking; returns true on arrival, false on timeout/abort.
     *  maxSeconds caps the attempt so a truly-blocked path can't hang. */
    private boolean walkCore(double tx, double tz, double tol, int maxSeconds) {
        running = true;
        int maxTicks = maxSeconds * 20;             // 20Hz nav tick (one per game tick, like Baritone)
        double prevDist = Double.MAX_VALUE;
        int jumpTicks = 0;
        int targetCellX = (int) Math.floor(tx), targetCellZ = (int) Math.floor(tz);
        if (preciseAim) hz.releaseAim();            // take rotation off the humanizer; we steer directly
        try {
            for (int i = 0; i < maxTicks && running; i++) {
                Object player = ga.localPlayer();
                double[] p = ga.positionOf(player);
                double dx = tx - p[0], dz = tz - p[2];
                double dist = Math.hypot(dx, dz);
                // arrival: within tolerance OR feet on the exact target cell (Baritone's feet.equals(dest))
                boolean feetOnCell = (int) Math.floor(p[0]) == targetCellX && (int) Math.floor(p[2]) == targetCellZ;
                if (dist <= tol || feetOnCell) { arrive(); return true; }

                // yaw to face the cell centre (MC yaw: 0=+Z, increases toward -X)
                float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                boolean facing;
                if (preciseAim) {
                    // re-aim EXACTLY at the cell centre every tick -> forward always tracks the line
                    // to the cell (this continuous re-centring is what stops the body drifting off).
                    ga.setRotation(player, yaw, 0f);
                    facing = true;                  // we just set it, so we are facing by construction
                } else {
                    hz.lookAt(yaw, 0f);             // stealth: eased/jittered turn, walk only once aimed
                    float[] r = ga.rotationOf(player);
                    facing = Math.abs(angDiff(yaw, r[0])) < FACE_BEFORE_MOVE;
                }
                hz.forward(facing);

                // auto-jump: facing + walking but no forward progress => against a step/obstacle -> pulse
                // jumps to climb. Hysteresis via jumpTicks so we don't bunny-hop the whole way.
                double progress = prevDist - dist;
                if (facing && progress < STALL) jumpTicks = Math.max(jumpTicks, 8); // ~0.4s of jumping
                hz.jump(jumpTicks > 0);
                if (jumpTicks > 0) jumpTicks--;

                prevDist = dist;
                Thread.sleep(50);
            }
        } catch (Throwable t) { Client.log("prism nav: walkTo threw: " + t); }
        finally { stopMotion(); }
        return false;
    }

    public void stop() { running = false; stopMotion(); }

    /** Pillar up `levels` blocks by placing a throwaway block under the feet at each jump apex (the
     *  Baritone self-extraction move). Requires a placeable block selected in the hotbar. Look down,
     *  jump, and the instant the feet clear the old cell, place a block there by coordinate; land on it.
     *  Returns the number of levels actually gained. Used to climb out of self-dug pits. */
    public int pillarUp(int levels, int maxSeconds) {
        running = true;
        long dl = System.currentTimeMillis() + maxSeconds * 1000L;
        int gained = 0, fails = 0;
        try {
            if (preciseAim) hz.releaseAim();
            try { ga.giveHeldBlock(); } catch (Throwable t) { Client.log("prism pillar: giveHeldBlock failed -> " + t); }
            while (running && gained < levels && fails < 3 && System.currentTimeMillis() < dl) {
                Object player = ga.localPlayer();
                double[] p = ga.positionOf(player);
                int fx = (int)Math.floor(p[0]), fy = (int)Math.floor(p[1]), fz = (int)Math.floor(p[2]);
                ga.setRotation(player, ga.rotationOf(player)[0], 90f);   // look straight down
                hz.jump(true);
                boolean placed = false; double apex = p[1];
                for (int t = 0; t < 22 && running; t++) {                // watch for the feet to clear cell fy
                    double[] q = ga.positionOf(ga.localPlayer());
                    apex = Math.max(apex, q[1]);
                    if (q[1] >= fy + 1.0) {                              // feet above the old cell -> place into it
                        ga.placeAgainst(fx, fy - 1, fz, 1, fx + 0.5, fy, fz + 0.5);  // click block below, UP face
                        placed = true; break;
                    }
                    Thread.sleep(20);
                }
                hz.jump(false);
                Thread.sleep(350);                                       // settle/land on the placed block
                double[] a = ga.positionOf(ga.localPlayer());
                Client.log(String.format("prism pillar: feet=%d apex=%.2f placed=%b -> y=%.2f", fy, apex, placed, a[1]));
                if ((int)Math.floor(a[1]) > fy) { gained++; fails = 0; }
                else { fails++; }
            }
        } catch (Throwable t) { Client.log("prism nav: pillarUp threw: " + t); }
        finally { hz.jump(false); }
        return gained;
    }

    private void arrive() { stopMotion(); }
    private void stopMotion() {
        hz.forward(false); hz.jump(false); hz.releaseAim();
    }

    private static double angDiff(double a, double b) {
        double d = (a - b) % 360.0;
        if (d >= 180) d -= 360; if (d < -180) d += 360;
        return d;
    }

    /** Walk an A* waypoint list (feet positions) in order. Intermediate legs use a tight
     *  tolerance so we don't cut corners; the final leg uses the normal arrival tol. */
    public boolean followPath(java.util.List<int[]> path, int maxSecPerLeg) {
        if (path == null || path.size() < 2) return path != null;
        running = true;   // arm before the loop (stop() can still flip it to interrupt)
        int failed = 0;
        for (int i = 1; i < path.size() && running; i++) {
            int[] wp = path.get(i);
            boolean last = (i == path.size() - 1);
            // Best-effort: a stuck leg doesn't abort the whole route -- skip to the next
            // waypoint (a later one may be reachable from where we ended up). Bail only if
            // many consecutive legs fail (genuinely wedged).
            if (!walkCore(wp[0] + 0.5, wp[2] + 0.5, last ? TOL : 1.4, maxSecPerLeg)) {
                if (++failed >= 4) { Client.log("prism nav: wedged at leg " + i + ", aborting path"); return false; }
            } else failed = 0;
        }
        return true;
    }

    // ---- gated proof: pillar up N blocks from where the player stands ----
    public void pillarTest(int levels) {
        Thread t = new Thread(() -> {
            try {
                Object player = null;
                for (int i = 0; i < 200 && player == null; i++) {
                    try { player = ga.localPlayer(); } catch (Throwable e) { player = null; Thread.sleep(100); }
                }
                if (player == null) { Client.log("prism pillar selftest: no player, abort"); return; }
                double[] p0 = ga.positionOf(player);
                Client.log(String.format("prism pillar selftest: start y=%.1f, pillaring %d levels (need a block in hotbar)", p0[1], levels));
                long t0 = System.currentTimeMillis();
                int g = pillarUp(levels, 30);
                double[] p1 = ga.positionOf(ga.localPlayer());
                Client.log(String.format("prism pillar selftest: gained %d levels, y %.1f -> %.1f in %.1fs",
                        g, p0[1], p1[1], (System.currentTimeMillis() - t0) / 1000.0));
            } catch (Throwable e) { Client.log("prism pillar selftest threw: " + e); }
        }, "prism-pillar-selftest");
        t.setDaemon(true); t.start();
    }

    // ---- gated proof: A* to a point offset from spawn, then follow the path ----
    public void pathTest(double offX, double offZ) {
        Thread t = new Thread(() -> {
            try {
                Object player = null;
                for (int i = 0; i < 200 && player == null; i++) {
                    try { player = ga.localPlayer(); } catch (Throwable e) { player = null; Thread.sleep(100); }
                }
                if (player == null) { Client.log("prism path selftest: no player, abort"); return; }
                double[] p0 = ga.positionOf(player);
                int sx = (int)Math.floor(p0[0]), sy = (int)Math.floor(p0[1]), sz = (int)Math.floor(p0[2]);
                int gx = sx + (int)offX, gz = sz + (int)offZ;
                Pathfinder pf = new Pathfinder(m, loader);
                int gy = sy;   // aim at the goal column at start elevation; A*'s drop/step + the
                               // proximity tolerance settle onto real ground (avoids treetop goals)
                Client.log(String.format("prism path selftest: A* [%d,%d,%d] -> [%d,~,%d]", sx, sy, sz, gx, gz));
                long t0 = System.currentTimeMillis();
                java.util.List<int[]> path = pf.find(sx, sy, sz, gx, gy, gz, 20000, 2.5);
                if (path == null) { Client.log("prism path selftest: NO PATH found (cap/blocked)"); return; }
                Client.log(String.format("prism path selftest: path found, %d waypoints in %dms; following...",
                        path.size(), System.currentTimeMillis() - t0));
                int[] w0=path.get(0), w1=path.get(Math.min(1,path.size()-1)), wL=path.get(path.size()-1);
                Client.log(String.format("prism path diag: wp[0]=[%d,%d,%d] wp[1]=[%d,%d,%d] wp[last]=[%d,%d,%d]",
                        w0[0],w0[1],w0[2], w1[0],w1[1],w1[2], wL[0],wL[1],wL[2]));
                boolean ok = followPath(path, 12);
                double[] p1 = ga.positionOf(ga.localPlayer());
                double err = Math.hypot(gx + 0.5 - p1[0], gz + 0.5 - p1[2]);
                Client.log(String.format("prism path selftest: %s end[%.1f,%.1f,%.1f] err=%.2f total=%.1fs",
                        ok ? "ARRIVED" : "ABORTED", p1[0], p1[1], p1[2], err, (System.currentTimeMillis() - t0) / 1000.0));
            } catch (Throwable e) { Client.log("prism path selftest threw: " + e); }
        }, "prism-path-selftest");
        t.setDaemon(true); t.start();
    }

    // ---- gated proof: navigate to a point offset from spawn, log arrival ----
    public void selfTest(double offX, double offZ) {
        Thread t = new Thread(() -> {
            try {
                Object player = null;
                for (int i = 0; i < 200 && player == null; i++) {
                    try { player = ga.localPlayer(); } catch (Throwable e) { player = null; Thread.sleep(100); }
                }
                if (player == null) { Client.log("prism nav selftest: no player, abort"); return; }
                double[] p0 = ga.positionOf(player);
                double tx = p0[0] + offX, tz = p0[2] + offZ;
                Client.log(String.format("prism nav selftest: start[%.1f,%.1f] -> target[%.1f,%.1f] (%.1f blocks)",
                        p0[0], p0[2], tx, tz, Math.hypot(offX, offZ)));
                long t0 = System.currentTimeMillis();
                boolean ok = walkTo(tx, tz, 25);
                double[] p1 = ga.positionOf(ga.localPlayer());
                double err = Math.hypot(tx - p1[0], tz - p1[2]);
                Client.log(String.format("prism nav selftest: %s end[%.1f,%.1f] err=%.2f in %.1fs",
                        ok ? "ARRIVED" : "TIMEOUT", p1[0], p1[2], err, (System.currentTimeMillis() - t0) / 1000.0));
            } catch (Throwable e) { Client.log("prism nav selftest threw: " + e); }
        }, "prism-nav-selftest");
        t.setDaemon(true); t.start();
    }
}
