package prism;

import javax.swing.JComponent;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Collections;
import java.util.List;

// Phase 1c ESP -- EXTERNAL OVERLAY mode (the simpler/stealthier of the two
// settings; the in-game render-hook box mode is esp.mode=hook, TODO). Draws a
// top-down RADAR window rotated to the player's facing: color-coded ore dots
// from the live World.scanOres feed, range rings, and a player marker. No native
// click-through needed -- a small corner window that doesn't sit over the
// crosshair. A background thread polls the game; Swing paints the snapshot.
public class Esp {
    private final Mappings m;
    private final ClassLoader loader;
    private final Config cfg;

    private volatile List<int[]> hits = Collections.emptyList(); // {x,y,z,rgb}
    private volatile double px, py, pz;
    private volatile float yaw;
    private volatile boolean inWorld = false;
    private volatile boolean running = true;

    private static final int SIZE = 260;          // window px
    private static final int PAD  = 12;
    private final int radarR = (SIZE - 2 * PAD) / 2;

    public Esp(Mappings m, ClassLoader loader, Config cfg) {
        this.m = m; this.loader = loader; this.cfg = cfg;
    }

    public void start() {
        SwingUtilities.invokeLater(this::buildWindow);
        Thread t = new Thread(this::pollLoop, "prism-esp");
        t.setDaemon(true);
        t.start();
        Client.log("prism ESP: external overlay started (radius=" + cfg.espRadius
                + " interval=" + cfg.espIntervalMs + "ms)");
    }

    public void stop() { running = false; }

    // ---- data thread: resolve once, poll the live game ----
    private void pollLoop() {
        GameAccess ga;
        World world;
        try {
            ga = new GameAccess(m, loader);
            world = new World(m, loader);
        } catch (Throwable t) {
            Client.log("prism ESP: resolve failed: " + t); return;
        }
        while (running) {
            try {
                Object player = ga.localPlayer();
                double[] p = ga.positionOf(player);
                float[] rot = ga.rotationOf(player);
                px = p[0]; py = p[1]; pz = p[2]; yaw = rot[0];
                hits = world.scanOres((int) px, (int) py, (int) pz, cfg.espRadius);
                inWorld = true;
            } catch (Throwable t) {
                inWorld = false;   // between worlds / menu
            }
            try { Thread.sleep(cfg.espIntervalMs); } catch (InterruptedException e) { break; }
        }
    }

    // ---- overlay window ----
    private void buildWindow() {
        try {
            JWindow w = new JWindow();
            w.setAlwaysOnTop(true);
            w.setFocusableWindowState(false);
            try { w.setBackground(new Color(0, 0, 0, 0)); }   // per-pixel translucent (may be unsupported)
            catch (Throwable t) { Client.log("prism ESP: translucency unsupported, opaque window: " + t); }
            w.setSize(SIZE, SIZE);
            w.setLocation(24, 24);
            Radar radar = new Radar();
            w.setContentPane(radar);
            makeDraggable(w, radar);   // detached + movable: park it anywhere
            w.setVisible(true);

            // repaint on the EDT at ~10fps independent of the poll cadence
            new javax.swing.Timer(100, e -> w.getContentPane().repaint()).start();
            Client.log("prism ESP: overlay window visible=" + w.isVisible()
                    + " at " + w.getLocation() + " size " + w.getSize());
        } catch (Throwable t) {
            Client.log("prism ESP: window build FAILED: " + t);
        }
    }

    // drag the borderless window by clicking anywhere on the radar
    private void makeDraggable(JWindow w, JComponent c) {
        final Point[] anchor = { null };
        MouseAdapter ma = new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e)  { anchor[0] = e.getPoint(); }
            @Override public void mouseReleased(MouseEvent e) { anchor[0] = null; }
            @Override public void mouseDragged(MouseEvent e) {
                if (anchor[0] == null) return;
                Point loc = w.getLocation();
                w.setLocation(loc.x + e.getX() - anchor[0].x, loc.y + e.getY() - anchor[0].y);
            }
        };
        c.addMouseListener(ma);
        c.addMouseMotionListener(ma);
    }

    private class Radar extends JComponent {
        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int cx = SIZE / 2, cy = SIZE / 2;

            // backdrop
            g.setColor(new Color(0, 0, 0, 150));
            g.fillRoundRect(2, 2, SIZE - 4, SIZE - 4, 18, 18);
            g.setColor(new Color(120, 120, 140, 180));
            g.setStroke(new BasicStroke(1f));
            g.drawRoundRect(2, 2, SIZE - 4, SIZE - 4, 18, 18);

            // range rings (full + half radius)
            g.setColor(new Color(90, 90, 110, 160));
            g.drawOval(cx - radarR, cy - radarR, radarR * 2, radarR * 2);
            g.drawOval(cx - radarR / 2, cy - radarR / 2, radarR, radarR);

            g.setFont(new Font("Consolas", Font.PLAIN, 10));
            if (!inWorld) {
                g.setColor(new Color(220, 220, 220, 200));
                g.drawString("prism  (no world)", PAD, PAD + 4);
                drawPlayer(g, cx, cy);
                return;
            }

            List<int[]> h = hits;                       // snapshot ref
            double scale = (double) radarR / cfg.espRadius;
            double yawRad = Math.toRadians(yaw);
            double fX = -Math.sin(yawRad), fZ = Math.cos(yawRad);   // player forward (x,z)
            double rX =  Math.cos(yawRad), rZ = Math.sin(yawRad);   // player right

            for (int[] o : h) {
                double dx = o[0] + 0.5 - px, dz = o[2] + 0.5 - pz;
                double fwd = dx * fX + dz * fZ;          // ahead(+) / behind(-)
                double rgt = dx * rX + dz * rZ;          // right(+) / left(-)
                int sx = cx + (int) Math.round(rgt * scale);
                int sy = cy - (int) Math.round(fwd * scale);

                int rgb = o[3];
                int dy = o[1] - (int) py;                // vertical delta -> brightness
                Color c = shade(rgb, dy);
                g.setColor(c);
                g.fillOval(sx - 2, sy - 2, 5, 5);
                if (dy != 0) {                            // tiny up/down tick
                    g.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 200));
                    g.drawString(dy > 0 ? "↑" : "↓", sx + 3, sy + 3);
                }
            }

            drawPlayer(g, cx, cy);
            g.setColor(new Color(230, 230, 230, 220));
            g.drawString(String.format("prism  %d ores  r%d", h.size(), cfg.espRadius), PAD, PAD + 4);
            g.drawString(String.format("XYZ %.0f %.0f %.0f", px, py, pz), PAD, SIZE - PAD + 2);
        }

        private void drawPlayer(Graphics2D g, int cx, int cy) {
            g.setColor(Color.WHITE);
            // upward-pointing triangle = player facing "up"
            int[] xs = { cx, cx - 4, cx + 4 };
            int[] ys = { cy - 6, cy + 4, cy + 4 };
            g.fillPolygon(xs, ys, 3);
        }

        // brighten ores above the player, dim ones below
        private Color shade(int rgb, int dy) {
            float f = Math.max(0.45f, Math.min(1.3f, 1f + dy * 0.03f));
            int r = clamp((int) (((rgb >> 16) & 0xFF) * f));
            int g = clamp((int) (((rgb >> 8) & 0xFF) * f));
            int b = clamp((int) ((rgb & 0xFF) * f));
            return new Color(r, g, b, 235);
        }
        private int clamp(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
    }
}
