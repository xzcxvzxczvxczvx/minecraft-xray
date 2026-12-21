package prism;

// Phase 1e (mine primitive) -- break a target block by driving the Humanizer: aim the
// crosshair at the block centre, hold attack, poll until the block turns to air. With
// the X-ray ore scan (finds the block) + the Navigator (walks adjacent), this closes the
// find -> go -> mine loop. All motion/aim/dig still routes through the Humanizer.
public class Miner {
    private final Humanizer hz;
    private final GameAccess ga;
    private final World world;            // dedicated instance (shared scan-thread mutPos isn't re-entrant)
    private static final double EYE = 1.62;   // player eye height above feet

    public Miner(Humanizer hz, Mappings m, ClassLoader loader) throws Exception {
        this.hz = hz;
        this.ga = new GameAccess(m, loader);
        this.world = new World(m, loader, new String[0]);
    }

    /** Aim at block (x,y,z) and hold attack until it breaks (turns to air) or timeout. */
    public boolean mineBlock(int x, int y, int z, int maxSeconds) {
        try {
            if (world.isAir(x, y, z)) return true;             // already gone
            double bx = x + 0.5, by = y + 0.5, bz = z + 0.5;
            hz.releaseAim();                                    // take rotation off the humanizer: mining
            aimAt(bx, by, bz);                                 // needs the crosshair EXACTLY on the block,
            Thread.sleep(80);                                  // not the jittered/eased human aim (which
                                                               // wobbles off the target -> misses -> "stuck")
            hz.attack(true);
            int ticks = maxSeconds * 10;
            for (int i = 0; i < ticks; i++) {
                aimAt(bx, by, bz);                              // keep the crosshair dead-on each poll
                if (world.isAir(x, y, z)) { hz.attack(false); return true; }
                Thread.sleep(100);
            }
            hz.attack(false);
            return false;
        } catch (Throwable t) { Client.log("prism miner: mineBlock threw: " + t); hz.attack(false); return false; }
    }

    /** Coordinate break (reliable/own-server mode): break (x,y,z) by COORDINATE via the game's
     *  destroyBlock -- no aiming, no hold-attack, so it can't miss/drift onto the wrong block. Loops
     *  (creative breaks on the first call; survival accrues a tick of damage per call) until the block
     *  turns to air or timeout. Server enforces reach, so the caller must be within ~4.5 blocks. */
    public boolean breakBlock(int x, int y, int z, int maxSeconds) {
        try {
            if (world.isAir(x, y, z)) return true;
            int ticks = maxSeconds * 10;
            for (int i = 0; i < ticks; i++) {
                ga.breakBlock(x, y, z);
                if (world.isAir(x, y, z)) return true;
                Thread.sleep(100);
            }
            return world.isAir(x, y, z);
        } catch (Throwable t) { Client.log("prism miner: breakBlock threw: " + t); return false; }
    }

    /** PRECISE aim at a world point from the player's eye -- set rotation directly (no jitter/easing)
     *  so the crosshair lands exactly on the target block. */
    private void aimAt(double bx, double by, double bz) throws Exception {
        Object player = ga.localPlayer();
        double[] p = ga.positionOf(player);
        double dx = bx - p[0], dy = by - (p[1] + EYE), dz = bz - p[2];
        double horiz = Math.hypot(dx, dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));
        ga.setRotation(player, yaw, pitch);
    }

    public void stop() { try { hz.attack(false); } catch (Throwable ignore) {} }

    // ---- gated proof: mine the block directly below the player (always solid) ----
    public void selfTest() {
        Thread t = new Thread(() -> {
            try {
                Object player = null;
                for (int i = 0; i < 200 && player == null; i++) {
                    try { player = ga.localPlayer(); } catch (Throwable e) { player = null; Thread.sleep(100); }
                }
                if (player == null) { Client.log("prism miner selftest: no player, abort"); return; }
                double[] p = ga.positionOf(player);
                int x = (int) Math.floor(p[0]), y = (int) Math.floor(p[1]) - 1, z = (int) Math.floor(p[2]);
                Client.log(String.format("prism miner selftest: mining block below [%d,%d,%d]", x, y, z));
                long t0 = System.currentTimeMillis();
                boolean ok = mineBlock(x, y, z, 15);
                Client.log(String.format("prism miner selftest: %s in %.1fs",
                        ok ? "BROKE block" : "TIMEOUT (not broken)", (System.currentTimeMillis() - t0) / 1000.0));
            } catch (Throwable e) { Client.log("prism miner selftest threw: " + e); }
        }, "prism-miner-selftest");
        t.setDaemon(true); t.start();
    }
}
