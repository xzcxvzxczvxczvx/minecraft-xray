package prism;

import java.util.Collections;
import java.util.List;

// In-game GL box ESP (esp.boxes). Two threads:
//   - slow scan thread: World.scanOres around the player every esp.interval_ms.
//   - fast project thread (~30Hz): read camera (eye pos + yaw + pitch), transform
//     each cached ore's cube corners into camera tangent-space (camRight/camFwd,
//     camUp/camFwd) and push the 12 edges as GL_LINES to GlBridge. The native
//     SwapBuffers hook applies FOV/aspect -> NDC and draws inside the frame, so
//     it works in true fullscreen at any resolution.
public class Boxes {
    private final Mappings m;
    private final ClassLoader loader;
    private final Config cfg;

    private volatile List<int[]> hits = Collections.emptyList(); // {x,y,z,rgb}
    private volatile boolean running = true;

    // live projection scale (1/tanHalfFovX, 1/tanHalfFovY) read from the game's
    // actual projection matrix -> adapts to FOV, aspect AND dynamic FOV effects.
    private float m00 = 0.803f, m11 = 1.428f;   // sane 70deg / 16:9 fallback

    private static final double EYE = 1.62;          // camera height above feet
    private static final int STRIDE = 6;             // floats per vertex (2D radar push)
    private static final int STRIDE3 = 7;            // floats per vertex (3D box VBO: x,y,z,r,g,b,a)
    // 12 edges of a unit cube as pairs of corner indices (bit0=x,bit1=y,bit2=z)
    private static final int[][] EDGES = {
        {0,1},{2,3},{4,5},{6,7},   // x-dir
        {0,2},{1,3},{4,6},{5,7},   // y-dir
        {0,4},{1,5},{2,6},{3,7}    // z-dir
    };

    public Boxes(Mappings m, ClassLoader loader, Config cfg) {
        this.m = m; this.loader = loader; this.cfg = cfg;
    }

    private GameAccess ga;                 // used by the per-frame callback
    private volatile boolean worldDirty;   // ore filter changed -> rebuild World
    private boolean chunkWarned, loopWarned, scanOnce;   // one-shot diagnostics
    private float[] buf = new float[0];    // reused vertex scratch (render thread only)
    private final double[] ca = new double[8], cbv = new double[8];
    private final boolean[] ok = new boolean[8];

    // per-chunk GPU buffers (Wurst-style): the scan thread builds geometry for only the
    // chunks that changed and queues it; the render thread drains the queue and uploads
    // each chunk's small buffer via GlBridge.setChunkGeom. Geometry is stored RELATIVE to
    // geomOrigin (block coords) so 32-bit floats stay precise; the origin only moves when
    // the player travels far (> REBASE), which re-pushes all cached chunks with it.
    private static final int REBASE = 4096;
    private volatile int[] geomOrigin;    // reference point for all box geometry (null until first scan)
    private volatile boolean rebased;     // origin just moved -> drain the whole queue this frame
    private final java.util.concurrent.ConcurrentLinkedQueue<Object[]> geomQ = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private boolean boxesShown;
    private volatile boolean repushAll;   // boxes toggled on -> re-push all cached chunks

    public void start() {
        if (!GlBridge.available()) {
            Client.log("prism boxes: GlBridge native not registered -- aborting box ESP");
            return;
        }
        try { ga = new GameAccess(m, loader); }
        catch (Throwable t) { Client.log("prism boxes: GameAccess resolve failed: " + t); return; }
        // NOTE: the in-game settings menu is now the single HudMenu driven by
        // RenderHook (frameCb). The legacy per-Boxes Menu is retired -- running both
        // made them fight over the one uploadPanel slot each frame (visible flicker).

        Thread scan = new Thread(this::scanLoop, "prism-box-scan");
        scan.setDaemon(true); scan.start();

        // project once per FRAME on the render thread (frame-synced -> no lag)
        frameRef = this::frame;
        GlBridge.frameCb = frameRef;
        Client.log("prism boxes: in-game GL ESP armed per-frame (radius=" + cfg.espRadius + ")");
    }

    private Runnable frameRef;

    /** Stop the scan thread and unhook our per-frame callback (hot-reload). */
    public void stop() {
        running = false;
        try { GlBridge.uploadPanel(null, 0, 0, 0, 0, 0, 0, false); } catch (Throwable ignore) {}
        try { GlBridge.clearChunks(); } catch (Throwable ignore) {}
        if (GlBridge.frameCb == frameRef) { GlBridge.frameCb = null; GlBridge.push(null, 0); }
    }

    private void scanLoop() {
        World world;
        try { world = new World(m, loader, cfg.oreList); }
        catch (Throwable t) { Client.log("prism boxes: World resolve failed: " + t); return; }
        GameAccess ga;
        try { ga = new GameAccess(m, loader); }
        catch (Throwable t) { Client.log("prism boxes: GameAccess resolve failed: " + t); return; }
        int lastOreEpoch = cfg.oreEpoch;
        while (running) {
            try {
                if (worldDirty || lastOreEpoch != cfg.oreEpoch) {   // ore filter changed in the menu
                    worldDirty = false; lastOreEpoch = cfg.oreEpoch;
                    try { world = new World(m, loader, cfg.oreList); } catch (Throwable ignore) {}
                }
                Object player = ga.localPlayer();
                double[] p = ga.positionOf(player);
                // establish/rebase the geometry origin BEFORE building geometry, so the
                // buffers and the per-frame matrix agree on the reference point.
                int[] go = geomOrigin;
                boolean farMoved = go != null && (Math.abs(p[0] - go[0]) > REBASE || Math.abs(p[2] - go[2]) > REBASE);
                if (go == null || farMoved) geomOrigin = new int[]{ (int) p[0], (int) p[1], (int) p[2] };
                List<int[]> found;
                boolean changed = true;                    // did the ore set change this pass?
                if (cfg.chunkScan) {
                    try { found = world.scanAround((int) p[0], (int) p[2], cfg.chunkRadius); changed = world.changedLastScan(); }
                    catch (Throwable t) {
                        if (!chunkWarned) { chunkWarned = true; Client.log("prism boxes: chunkScan threw -> " + t); }
                        found = world.scanOres((int) p[0], (int) p[1], (int) p[2], cfg.espRadius, cfg.espRadiusY);
                    }
                } else {
                    found = world.scanOres((int) p[0], (int) p[1], (int) p[2], cfg.espRadius, cfg.espRadiusY);
                }
                hits = found;   // full set for the radar (naturally limited by its Zoom range)
                // Hand per-chunk geometry deltas to the render thread: removals always,
                // (re)uploads only for chunks that changed -> no full rebuild, no cap.
                for (Long k : world.drainGone()) geomQ.add(new Object[]{ k, null, 0 });
                List<Long> dirty = world.drainDirty();
                if (cfg.boxes) {
                    if (repushAll || farMoved) {           // re-push everything with the (new) origin
                        repushAll = false; rebased = true;
                        for (Long k : world.cachedKeys()) enqueueChunk(world, k);
                    } else {
                        for (Long k : dirty) enqueueChunk(world, k);
                    }
                }
                if (!scanOnce) { scanOnce = true; Client.log("prism boxes: first scan ok, hits=" + hits.size() + " (chunkScan=" + cfg.chunkScan + ")"); }
            } catch (Throwable t) { if (!loopWarned) { loopWarned = true; Client.log("prism boxes: scanLoop body threw -> " + t); } }
            sleep(cfg.espIntervalMs);
        }
    }

    // pull (m00, m11) from the live projection matrix; keep last good value if the
    // read lands on the GUI ortho matrix (filter to a plausible perspective range).
    private void readProjScale() {
        try {
            float[] s = ga.projectionScale();   // from real FOV + window aspect
            dbgRawA = s[0]; dbgRawB = s[1];
            if (s[0] > 0.05f && s[0] < 12f && s[1] > 0.05f && s[1] < 12f) { m00 = s[0]; m11 = s[1]; dbgAccepted = true; }
            else dbgAccepted = false;
        } catch (Throwable ignore) { dbgAccepted = false; }
    }

    float dbgRawA, dbgRawB; boolean dbgAccepted; int dbgN; boolean bobForced; String dbgCamSrc = "?";

    // Per-frame projector (render thread, via GlBridge.renderFrame). Uses the
    // INTERPOLATED camera position so boxes stay locked to the world at any FPS.
    private void frame() {
        try {
            if (!bobForced) {                    // force view bobbing OFF so the world doesn't
                try { ga.setViewBobbing(false); bobForced = true; Client.log("prism: set view bobbing off"); }
                catch (Throwable ignore) {}      // sway -> the GPU-matrix boxes stay locked to blocks
            }
            if (ga.screenOpen()) { GlBridge.clearChunks(); GlBridge.push(null, 0); geomQ.clear(); boxesShown = false; return; }
            readProjScale();
            Object player = ga.localPlayer();   // gate: are we in a world?
            double[] eye; float[] rot;
            try {                                              // interpolated render eye + rotation
                double[] cv = ga.cameraView();
                eye = new double[]{ cv[0], cv[1], cv[2] };
                rot = new float[]{ (float) cv[3], (float) cv[4] };
                dbgCamSrc = "camera";
            } catch (Throwable t) {                            // fallback: raw player pos/rot (TICK pos -> stutters)
                if (!"fallback".equals(dbgCamSrc)) Client.log("prism: cameraView FAILED, using raw pos -> " + t);
                dbgCamSrc = "fallback";
                double[] p = ga.positionOf(player);
                eye = new double[]{ p[0], p[1] + EYE, p[2] };
                rot = ga.rotationOf(player);
            }

            // --- 3D boxes: per-chunk GPU buffers, transformed by one matrix ---
            int[] go = geomOrigin;
            if (cfg.boxes && go != null) {
                if (!boxesShown) { repushAll = true; boxesShown = true; }   // toggled on -> re-push cached
                Object[] u; int budget = rebased ? Integer.MAX_VALUE : 48;  // rebase: drain all at once so old/
                rebased = false;                                            // new-origin buffers never mix
                while (budget-- > 0 && (u = geomQ.poll()) != null) {        // else cap uploads/frame
                    long key = (Long) u[0]; float[] g = (float[]) u[1]; int cnt = (int) u[2];
                    if (g == null) GlBridge.removeChunk(key); else GlBridge.setChunkGeom(key, g, cnt);
                }
                GlBridge.setView(buildView(eye, rot, new double[]{ go[0], go[1], go[2] }));   // matrix, same origin
            } else if (boxesShown) {
                GlBridge.clearChunks(); geomQ.clear(); boxesShown = false;
            }

            // --- 2D radar: CPU-projected NDC, cheap, rebuilt each frame ---
            List<int[]> h = hits;
            int need = (h.size() * 4 + 512) * STRIDE;
            if (buf.length < need) buf = new float[need];
            int v = 0;
            if (cfg.minimap) v = emitRadar(buf, v, h, eye[0], eye[2], rot[0]);
            GlBridge.push(buf, v / STRIDE);

            if (++dbgN % 150 == 0) Client.log(String.format(
                "prism dbg: camSrc=%s m00=%.4f m11=%.4f | eye=%.2f,%.2f,%.2f yaw=%.1f pitch=%.1f boxes=%b ores=%d",
                dbgCamSrc, m00, m11, eye[0], eye[1], eye[2], rot[0], rot[1], cfg.boxes, h.size()));
        } catch (Throwable ignore) {
            GlBridge.push(null, 0);   // not in world -> clear radar (chunk buffers persist)
        }
    }

    // Build one chunk's box line geometry (absolute world coords) and queue it for the
    // render thread to upload via setChunkGeom. 24 verts per ore (12 edges).
    private void enqueueChunk(World w, long key) {
        List<int[]> ores = w.chunkOres(key);
        geomQ.add(new Object[]{ key, buildChunkGeom(ores), ores.size() * 24 });
    }
    private float[] buildChunkGeom(List<int[]> ores) {
        int[] o0 = geomOrigin;                                   // geometry relative to the rebase origin
        int ox = o0 == null ? 0 : o0[0], oy = o0 == null ? 0 : o0[1], oz = o0 == null ? 0 : o0[2];
        float[] g = new float[ores.size() * 24 * STRIDE3];
        int gi = 0;
        for (int[] o : ores) {
            int rgb = o[3];
            float cr = ((rgb >> 16) & 0xFF) / 255f, cg = ((rgb >> 8) & 0xFF) / 255f, cb = (rgb & 0xFF) / 255f;
            for (int[] e : EDGES) {
                gi = corner(g, gi, o, e[0], ox, oy, oz, cr, cg, cb);
                gi = corner(g, gi, o, e[1], ox, oy, oz, cr, cg, cb);
            }
        }
        return g;
    }
    private static int corner(float[] g, int gi, int[] o, int idx, int ox, int oy, int oz, float r, float gg, float b) {
        g[gi++] = o[0] + (idx & 1) - ox;
        g[gi++] = o[1] + ((idx >> 1) & 1) - oy;
        g[gi++] = o[2] + ((idx >> 2) & 1) - oz;
        g[gi++] = r; g[gi++] = gg; g[gi++] = b; g[gi++] = 0.9f;
        return gi;
    }

    // Column-major view-projection matrix mapping origin-relative world coords -> clip:
    //   clip = ( m00*(right.d), m11*(up.d), 0, forward.d )  with d = vert - (eye-origin).
    // Same projection the CPU path used (perspective divide by forward distance), but
    // now the GPU does it, so box count no longer matters per-frame. View bobbing isn't
    // folded in here yet (boxes won't sway-track with bob on; planned follow-up).
    private float[] buildView(double[] eye, float[] rot, double[] origin) {
        double yaw = Math.toRadians(rot[0]), pitch = Math.toRadians(rot[1]);
        double cy = Math.cos(yaw), sy = Math.sin(yaw), cp = Math.cos(pitch), sp = Math.sin(pitch);
        double fx = -sy * cp, fy = -sp, fz = cy * cp;                 // forward (unit)
        double rx = -fz, ry = 0, rz = fx;                            // right = cross(f, up)
        double rl = Math.sqrt(rx * rx + rz * rz); if (rl < 1e-9) rl = 1; rx /= rl; rz /= rl;
        double ux = -fx * fy, uy = fx * fx + fz * fz, uz = -fz * fy; // up = cross(right, f)
        double ul = Math.sqrt(ux * ux + uy * uy + uz * uz); if (ul < 1e-9) ul = 1; ux /= ul; uy /= ul; uz /= ul;
        double ex = eye[0] - origin[0], ey = eye[1] - origin[1], ez = eye[2] - origin[2];   // eye, origin-relative
        double rDe = rx * ex + ry * ey + rz * ez, uDe = ux * ex + uy * ey + uz * ez, fDe = fx * ex + fy * ey + fz * ez;
        float[] m = new float[16];
        // columns: each is the coefficient of X/Y/Z, then the translation column
        m[0] = (float) (m00 * rx); m[1] = (float) (m11 * ux); m[2] = 0; m[3] = (float) fx;
        m[4] = (float) (m00 * ry); m[5] = (float) (m11 * uy); m[6] = 0; m[7] = (float) fy;
        m[8] = (float) (m00 * rz); m[9] = (float) (m11 * uz); m[10] = 0; m[11] = (float) fz;
        m[12] = (float) (-m00 * rDe); m[13] = (float) (-m11 * uDe); m[14] = 0; m[15] = (float) (-fDe);
        return m;
    }

    // in-world 3D wireframe boxes on ores, projected to NDC via the live matrix
    private int emitBoxes(float[] buf, int v, List<int[]> h, double[] eye, float[] rot, double[] bob) {
        double yaw = Math.toRadians(rot[0]), pitch = Math.toRadians(rot[1]);
        double cy = Math.cos(yaw), sy = Math.sin(yaw), cp = Math.cos(pitch), sp = Math.sin(pitch);
        double fx = -sy * cp, fy = -sp, fz = cy * cp;                 // forward (unit)
        double rx = -fz, ry = 0, rz = fx;                             // right = cross(f, up)
        double rl = Math.sqrt(rx*rx + rz*rz); if (rl < 1e-9) rl = 1;
        rx /= rl; rz /= rl;
        double ux = -fx*fy, uy = fx*fx + fz*fz, uz = -fz*fy;          // up = cross(right, f)
        double ul = Math.sqrt(ux*ux + uy*uy + uz*uz); if (ul < 1e-9) ul = 1;
        ux /= ul; uy /= ul; uz /= ul;
        double ex = eye[0], ey = eye[1], ez = eye[2];

        for (int[] o : h) {
            double dxc = o[0] + 0.5 - ex, dyc = o[1] + 0.5 - ey, dzc = o[2] + 0.5 - ez;
            if (dxc*fx + dyc*fy + dzc*fz < 0.2) continue;             // cull behind camera
            int rgb = o[3];
            float cr = ((rgb >> 16) & 0xFF) / 255f, cg = ((rgb >> 8) & 0xFF) / 255f, cb = (rgb & 0xFF) / 255f;
            for (int i = 0; i < 8; i++) {
                double dx = o[0] + (i & 1) - ex, dy = o[1] + ((i >> 1) & 1) - ey, dz = o[2] + ((i >> 2) & 1) - ez;
                double vr = dx*rx + dy*ry + dz*rz;   // view: right
                double vu = dx*ux + dy*uy + dz*uz;   //       up
                double vf = dx*fx + dy*fy + dz*fz;   //       forward (+)
                if (bob != null) {                   // MC bobView() in view space: Rx, then Rz, then translate
                    double cx2 = Math.cos(bob[3]), sx2 = Math.sin(bob[3]);
                    double vu1 = vu*cx2 - vf*sx2, vf1 = vu*sx2 + vf*cx2;
                    double cz2 = Math.cos(bob[2]), sz2 = Math.sin(bob[2]);
                    double vr1 = vr*cz2 - vu1*sz2, vu2 = vr*sz2 + vu1*cz2;
                    vr = vr1 + bob[0]; vu = vu2 + bob[1]; vf = vf1;
                }
                if (vf < 0.05) { ok[i] = false; continue; }
                ca[i] = (vr / vf) * m00;       // -> NDC
                cbv[i] = (vu / vf) * m11;
                ok[i] = true;
            }
            for (int[] e : EDGES) {
                if (!ok[e[0]] || !ok[e[1]]) continue;
                v = put(buf, v, ca[e[0]], cbv[e[0]], cr, cg, cb);
                v = put(buf, v, ca[e[1]], cbv[e[1]], cr, cg, cb);
            }
        }
        return v;
    }

    // top-down corner radar drawn IN-FRAME (so it shows in true fullscreen),
    // rotated to player facing. aspX keeps the disc round at any aspect ratio.
    private int emitRadar(float[] buf, int v, List<int[]> h, double px, double pz, float yawDeg) {
        double yaw = Math.toRadians(yawDeg);
        double sy = Math.sin(yaw), cy = Math.cos(yaw);
        float aspX = m00 / m11;                 // x-extent multiplier (= 1/aspect)
        float cx = -0.74f, cc = 0.70f;          // radar center in NDC (top-left)
        float rOut = 0.22f, rOutX = rOut * aspX;
        float gr = 0.55f, gg = 0.55f, gb = 0.68f;
        final int N = 32;
        for (int i = 0; i < N; i++) {
            double a0 = 2*Math.PI*i/N, a1 = 2*Math.PI*(i+1)/N;
            v = put(buf, v, cx+Math.cos(a0)*rOutX, cc+Math.sin(a0)*rOut, gr,gg,gb);
            v = put(buf, v, cx+Math.cos(a1)*rOutX, cc+Math.sin(a1)*rOut, gr,gg,gb);
            v = put(buf, v, cx+Math.cos(a0)*rOutX*0.5, cc+Math.sin(a0)*rOut*0.5, gr,gg,gb);
            v = put(buf, v, cx+Math.cos(a1)*rOutX*0.5, cc+Math.sin(a1)*rOut*0.5, gr,gg,gb);
        }
        int range = Math.max(16, cfg.radarRange);   // radar display zoom (independent of scan distance)
        double scaleY = rOut / range, scaleX = rOutX / range;
        double hx = 0.010 * aspX, hy = 0.010;
        for (int[] o : h) {
            double dx = o[0] + 0.5 - px, dz = o[2] + 0.5 - pz;
            if (Math.sqrt(dx*dx + dz*dz) > range) continue;
            double fwd = dx*(-sy) + dz*cy;      // ahead -> up
            double rgt = dx*cy + dz*sy;         // right -> +x
            double bx = cx + rgt*scaleX, by = cc + fwd*scaleY;
            int rgb = o[3];
            float cr = ((rgb>>16)&0xFF)/255f, cg = ((rgb>>8)&0xFF)/255f, cb = (rgb&0xFF)/255f;
            v = put(buf, v, bx-hx, by, cr,cg,cb); v = put(buf, v, bx+hx, by, cr,cg,cb);
            v = put(buf, v, bx, by-hy, cr,cg,cb); v = put(buf, v, bx, by+hy, cr,cg,cb);
        }
        // player arrow (outline triangle) pointing up
        float ax = 0.012f*aspX, ay = 0.018f;
        v = put(buf, v, cx, cc+ay, 1,1,1);        v = put(buf, v, cx-ax, cc-ay, 1,1,1);
        v = put(buf, v, cx-ax, cc-ay, 1,1,1);     v = put(buf, v, cx+ax, cc-ay, 1,1,1);
        v = put(buf, v, cx+ax, cc-ay, 1,1,1);     v = put(buf, v, cx, cc+ay, 1,1,1);
        return v;
    }

    private static int put(float[] b, int v, double a, double bb, float r, float g, float bl) {
        b[v++] = (float) a; b[v++] = (float) bb;
        b[v++] = r; b[v++] = g; b[v++] = bl; b[v++] = 0.9f;
        return v;
    }

    private static double d2(int[] o, double x, double y, double z) {
        double dx = o[0] - x, dy = o[1] - y, dz = o[2] - z;
        return dx*dx + dy*dy + dz*dz;
    }

    private void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { running = false; Thread.currentThread().interrupt(); } }
}
