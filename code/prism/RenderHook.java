package prism;

// Per-frame driver for the in-game settings menu. Driven by GlBridge.frameCb (the
// gl_overlay SwapBuffers per-frame callback), NOT the JVMTI Gui-rewrite hook: on
// Lunar, retransforming the mixin-saturated Gui.extractRenderState crashes the game
// (mixin conflict + the inserted prism/GlBridge call doesn't resolve through Lunar's
// Genesis classloader). frameCb is a native->system-loader call every frame on BOTH
// vanilla and Lunar, proven stable (the ESP uses it), so we tick the menu from there.
// The panel VISUAL is drawn by gl_overlay.cpp (uploadPanel/drawPanel) -- smooth
// Java2D TTF, one bulk upload, zero obfuscated MC reflection.
public class RenderHook {

    // set by Client (the game classloader, for GLFW input resolution)
    public static volatile ClassLoader gameLoader;

    private static volatile HudMenu menu;
    private static volatile boolean firstHit = true;

    // cfg is the SHARED Config the ESP also reads, so menu toggles drive the ESP live.
    public static void arm(Config cfg) {
        if (menu == null) menu = new HudMenu(cfg);
        firstHit = true;
        Log.info("RenderHook: menu armed (frameCb driver)");
    }

    // called every frame from GlBridge.frameCb (render thread, GL context current).
    public static void tick() {
        try {
            HudMenu m = menu;
            if (m != null) m.frame(gameLoader);
            if (firstHit) { firstHit = false; Log.info("menu driver firing (frameCb)"); }
        } catch (Throwable t) {
            if (firstHit) { firstHit = false; Log.error("menu frame threw", t); }
        }
    }

    public static void stop() {
        HudMenu m = menu;
        if (m != null) m.stop();
        menu = null;
    }
}
