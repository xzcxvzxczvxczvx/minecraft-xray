package prism;

// Phase 1d -- the humanizer: the SINGLE public interface for moving the real
// (injected) player. Everything upstream (Baritone pathing, the Lua scripts, the
// auto-miner) calls THIS, never the raw GameAccess.setRotation/setKey primitives.
// It owns a ~20Hz control tick that eases the camera toward a target rotation with
// jitter + a per-tick turn-speed cap, and holds the desired movement-key state, so
// nothing the player does happens with frame-perfect timing or robotic straight-line
// aim. This is the choke point the behavioral anti-cheat (Phase 2) is tuned against.
public class Humanizer {
    // logical action -> Options key field (resolved through the mapping by GameAccess)
    public static final String FORWARD="keyUp", BACK="keyDown", LEFT="keyLeft", RIGHT="keyRight",
                               JUMP="keyJump", SNEAK="keyShift", SPRINT="keySprint",
                               ATTACK="keyAttack", USE="keyUse";
    private static final String[] ALL_KEYS = { FORWARD, BACK, LEFT, RIGHT, JUMP, SNEAK, SPRINT, ATTACK, USE };

    private final GameAccess ga;
    private volatile boolean running = true;

    // rotation target (degrees); NaN target = "leave rotation alone" (user is aiming)
    private volatile float tgtYaw = Float.NaN, tgtPitch = Float.NaN;
    // desired key states (true = held); applied each tick
    private final java.util.Map<String,Boolean> want = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String,Boolean> applied = new java.util.concurrent.ConcurrentHashMap<>(); // last-pushed state

    // humanization knobs
    private static final float MAX_TURN = 22f;     // deg/tick cap (a fast human flick is ~20-30)
    private static final float EASE = 0.35f;       // fraction of remaining delta per tick (ease-out)
    private static final float SNAP = 0.6f;        // within this, stop adjusting
    private static final float JITTER = 0.45f;     // +/- deg noise so turns aren't perfectly straight

    public Humanizer(Mappings m, ClassLoader loader) throws Exception {
        this.ga = new GameAccess(m, loader);
        for (String k : ALL_KEYS) want.put(k, false);
    }

    public void start() {
        Thread t = new Thread(this::tickLoop, "prism-control");
        t.setDaemon(true); t.start();
        Client.log("prism control: humanizer armed (20Hz tick)");
    }

    public void stop() {
        running = false;
        try { for (String k : ALL_KEYS) ga.setKey(k, false); } catch (Throwable ignore) {}
    }

    // ---- public API (the only surface upstream code touches) ----

    /** Aim toward (yaw,pitch) in degrees; the tick loop eases there over several ticks. */
    public void lookAt(float yaw, float pitch) { tgtYaw = yaw; tgtPitch = pitch; }
    /** Release rotation control (hand the camera back). */
    public void releaseAim() { tgtYaw = Float.NaN; tgtPitch = Float.NaN; }

    /** Positioning glide: move the player to (tx,ty,tz) over a few sub-steps with small drift, ending
     *  EXACTLY on target. Deterministic arrival (no physics drift/wedge) but humanized sub-stepping --
     *  the shared positioning path the miner uses so moves are reliable yet carry the same drift. */
    private static final double POS_JITTER = 0.07;
    public void glideTo(double tx, double ty, double tz) {
        try {
            Object player = ga.localPlayer();
            double[] p = ga.positionOf(player);
            int steps = 4;
            for (int i = 1; i <= steps && running; i++) {
                double f = i / (double) steps;
                double jx = i < steps ? (Math.random() - 0.5) * 2 * POS_JITTER : 0;   // drift on the way,
                double jz = i < steps ? (Math.random() - 0.5) * 2 * POS_JITTER : 0;   // none on arrival
                ga.setPosition(player, p[0] + (tx - p[0]) * f + jx, p[1] + (ty - p[1]) * f, p[2] + (tz - p[2]) * f + jz);
                Thread.sleep(35);
            }
        } catch (Throwable t) { if (!glideErrLogged) { glideErrLogged = true; Client.log("prism control: glideTo failed -> " + t); } }
    }
    private boolean glideErrLogged;

    public void forward(boolean on) { want.put(FORWARD, on); }
    public void back(boolean on)    { want.put(BACK, on); }
    public void left(boolean on)    { want.put(LEFT, on); }
    public void right(boolean on)   { want.put(RIGHT, on); }
    public void jump(boolean on)    { want.put(JUMP, on); }
    public void sneak(boolean on)   { want.put(SNEAK, on); }
    public void sprint(boolean on)  { want.put(SPRINT, on); }
    public void attack(boolean on)  { want.put(ATTACK, on); }
    public void use(boolean on)     { want.put(USE, on); }

    /** True once the current aim target has been reached (or there is none). */
    public boolean aimSettled() {
        float ty = tgtYaw;
        if (Float.isNaN(ty)) return true;
        try {
            float[] r = ga.rotationOf(ga.localPlayer());
            return Math.abs(wrap(ty - r[0])) < SNAP * 2 && Math.abs(tgtPitch - r[1]) < SNAP * 2;
        } catch (Throwable t) { return false; }
    }

    // ---- the control tick: ease rotation + apply key state, ~20Hz ----
    private void tickLoop() {
        boolean keyErrLogged = false;
        while (running) {
            try {
                Object player = ga.localPlayer();           // throws until in a world
                float ty = tgtYaw;
                if (!Float.isNaN(ty)) {
                    float[] cur = ga.rotationOf(player);
                    float dy = wrap(ty - cur[0]), dp = tgtPitch - cur[1];
                    float ny, np;
                    if (Math.abs(dy) < SNAP) ny = cur[0];
                    else ny = cur[0] + clamp(dy * EASE, MAX_TURN) + jitter();
                    if (Math.abs(dp) < SNAP) np = cur[1];
                    else np = cur[1] + clamp(dp * EASE, MAX_TURN) + jitter();
                    ga.setRotation(player, ny, np);
                }
                // Only push a key when its desired state CHANGES -> when idle we don't stomp the
                // player's OWN key presses every tick (that was breaking manual movement/creative fly).
                for (String k : ALL_KEYS) {
                    boolean w = want.get(k);
                    Boolean last = applied.get(k);
                    if (last != null && last == w) continue;
                    try { ga.setKey(k, w); applied.put(k, w); }
                    catch (Throwable t) { if (!keyErrLogged) { keyErrLogged = true; Client.log("prism control: setKey " + k + " failed -> " + t); } }
                }
            } catch (Throwable ignore) { /* not in world yet */ }
            try { Thread.sleep(50); } catch (InterruptedException e) { running = false; Thread.currentThread().interrupt(); }
        }
    }

    private static float clamp(float v, float lim) { return v > lim ? lim : (v < -lim ? -lim : v); }
    private static float jitter() { return (float)((Math.random() - 0.5) * 2 * JITTER); }
    // wrap an angle delta to [-180,180] so we always turn the short way
    private static float wrap(float a) { a %= 360f; if (a >= 180f) a -= 360f; if (a < -180f) a += 360f; return a; }

    // ---- one-shot proof sequence (gated by config; logs positions to confirm motion) ----
    public void selfTest() {
        Thread t = new Thread(() -> {
            try {
                // wait for the world
                Object player = null;
                for (int i = 0; i < 200 && player == null; i++) {
                    try { player = ga.localPlayer(); } catch (Throwable e) { player = null; Thread.sleep(100); }
                }
                if (player == null) { Client.log("prism control selftest: no player after 20s, aborting"); return; }

                double[] p0 = ga.positionOf(player);
                float[] r0 = ga.rotationOf(player);
                Client.log(String.format("prism control selftest: start pos[%.1f,%.1f,%.1f] yaw=%.1f", p0[0], p0[1], p0[2], r0[0]));

                Thread.sleep(300);                              // human reaction delay before acting
                lookAt(r0[0] + 90f, 0f);                        // smooth 90-deg turn
                for (int i = 0; i < 40 && !aimSettled(); i++) Thread.sleep(50);
                float[] r1 = ga.rotationOf(ga.localPlayer());
                Client.log(String.format("prism control selftest: turned to yaw=%.1f (target %.1f)", r1[0], r0[0] + 90f));

                Thread.sleep(200);
                forward(true);                                  // walk forward ~2s
                Thread.sleep(2000);
                forward(false);

                Thread.sleep(300);
                double[] p1 = ga.positionOf(ga.localPlayer());
                double dx = p1[0] - p0[0], dz = p1[2] - p0[2];
                Client.log(String.format("prism control selftest: end pos[%.1f,%.1f,%.1f] moved dx=%.2f dz=%.2f dist=%.2f",
                        p1[0], p1[1], p1[2], dx, dz, Math.sqrt(dx*dx + dz*dz)));
                Client.log("prism control selftest: DONE (movement " + (Math.sqrt(dx*dx+dz*dz) > 1.0 ? "CONFIRMED" : "NOT detected") + ")");
            } catch (Throwable e) { Client.log("prism control selftest threw: " + e); }
        }, "prism-control-selftest");
        t.setDaemon(true); t.start();
    }
}
