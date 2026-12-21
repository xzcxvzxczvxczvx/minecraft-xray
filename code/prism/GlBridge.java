package prism;

// Bridge for prism's in-game GL box ESP. The native side DefineClass'es this into
// the SYSTEM classloader and RegisterNatives the push() method against
// gl_overlay.cpp. The prism.* payload (child URLClassLoader, parent = system)
// resolves prism.GlBridge via parent-first delegation to that system copy, so the
// registered native is the one it calls.
//
// Vertex layout: 6 floats per vertex [a, b, r, g, bl, alpha], where (a,b) are
// camera tangent-space coords (camRight/camFwd, camUp/camFwd); count = number of
// vertices (GL_LINES, so pairs). Pass verts=null to clear.
public class GlBridge {
    public static native void push(float[] verts, int count);

    // Cap-free 3D box ESP, ONE GPU buffer per chunk (Wurst/Meteor-style). setChunkGeom
    // uploads/replaces a single chunk's WORLD-space box geometry (7 floats/vert: x,y,z,
    // r,g,b,a); removeChunk drops a chunk that left range; clearChunks wipes all. Each
    // frame, setView sets the column-major view-projection matrix; the GPU transforms
    // every chunk buffer. So walking only re-uploads the few chunks that changed.
    public static native void setChunkGeom(long key, float[] verts, int count);
    public static native void removeChunk(long key);
    public static native void clearChunks();
    public static native void setView(float[] mat16);

    // Blit a Java2D-rendered GUI image into the game frame at an NDC rect. argb is
    // TYPE_INT_ARGB pixels (w*h). visible=false hides it (argb may be null).
    public static native void uploadPanel(int[] argb, int w, int h,
                                          float x0, float y0, float x1, float y1, boolean visible);

    // Called by the native SwapBuffers hook ONCE PER FRAME on the render thread,
    // so projection uses the exact frame's interpolated camera -> boxes stay glued
    // to the world with no lag. Boxes sets frameCb to its per-frame projector.
    public static volatile Runnable frameCb;
    public static void renderFrame() {
        Runnable r = frameCb;
        if (r != null) { try { r.run(); } catch (Throwable ignore) {} }
    }

    // Hot-reload anchor: lives in the system loader, survives across injects. Each
    // inject's started components (Boxes/Esp/RenderHook teardown) register their own
    // stopper here; a fresh inject calls stopAllPrevious() to run + clear EVERY one,
    // so stacked / partial re-injects can't leave a zombie scan thread behind (a
    // single slot only ever tracked the most-recent component -> earlier ones leaked).
    public static final java.util.List<Runnable> activeStops =
        new java.util.concurrent.CopyOnWriteArrayList<>();

    public static void register(Runnable stop) { if (stop != null) activeStops.add(stop); }

    public static void stopAllPrevious() {
        for (Runnable r : activeStops) { try { r.run(); } catch (Throwable ignore) {} }
        activeStops.clear();
        frameCb = null;
        // Backstop: if a stopper was ever lost (partial inject), interrupt any leftover
        // prism worker threads by name so no zombie scan/raster loop survives.
        try {
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                String n = t.getName();
                if (n != null && n.startsWith("prism-")) { try { t.interrupt(); } catch (Throwable ignore) {} }
            }
        } catch (Throwable ignore) {}
    }

    // true once the native side has registered push() (else calling it throws).
    public static boolean available() {
        try { push(null, 0); return true; }
        catch (Throwable t) { return false; }
    }

    // ---- robust render-loop hook (JVMTI bytecode path) ----
    //
    // The native JVMTI agent rewrites Minecraft's Gui.render to call onHud(gg) each
    // frame. The inserted INVOKESTATIC targets prism/GlBridge because THIS class lives
    // in the system loader, so the game's (Genesis/app) loader resolves it by
    // parent-first delegation. onHud forwards to the payload-loaded RenderHook.

    // payload registers this: gg -> RenderHook.draw(gg). Object = the live GuiGraphics.
    public static volatile java.util.function.Consumer<Object> hudCb;

    // Data-driven hook target so prism is client-agnostic (Lunar deobf vs vanilla obf).
    // Client sets these before the native agent retransforms. hookClass is the internal
    // (slashed) name the native side retransforms + the CFLH matches. hookMethod/hookDesc
    // are what the ASM Transformer matches: if hookDesc is null, match by name + the
    // GuiGraphics-first-param prefix; else require the exact descriptor (needed on obf
    // builds where the method name like "a" is heavily overloaded).
    public static volatile String hookClass;   // e.g. "net/minecraft/client/gui/Gui" or "giq"
    public static volatile String hookMethod;  // e.g. "extractRenderState" / "render" / "a"
    public static volatile String hookDesc;    // e.g. "(Lgiv;Lgis;)V"  (null -> prefix match)

    // called from inside MC's render pass (on the render thread) by the rewritten Gui.
    private static volatile boolean onHudLogged;
    public static void onHud(Object guiGraphics) {
        if (!onHudLogged) {
            onHudLogged = true;
            try {
                java.nio.file.Files.writeString(
                    java.nio.file.Path.of("C:\\Users\\user\\prism\\prism.log"),
                    "    -- GlBridge.onHud REACHED, hudCb=" + (hudCb != null) + System.lineSeparator(),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Throwable ignore) {}
        }
        java.util.function.Consumer<Object> c = hudCb;
        if (c != null) { try { c.accept(guiGraphics); } catch (Throwable ignore) {} }
    }

    // called by the native ClassFileLoadHook for the target class. Delegates to a
    // prism.Transformer loaded with asm.jar on its classpath. Returns rewritten
    // bytecode, or null to leave the class unchanged. Self-initialises the ASM loader.
    private static volatile Object transformer;
    private static volatile java.lang.reflect.Method transformMethod;
    public static byte[] transformClass(String name, byte[] data) {
        try {
            if (transformer == null) initTransformer();
            java.lang.reflect.Method m = transformMethod;
            if (m == null) return null;
            return (byte[]) m.invoke(transformer, name, data);
        } catch (Throwable t) { return null; }
    }
    private static synchronized void initTransformer() {
        if (transformer != null) return;
        try {
            java.net.URL[] cp = {
                new java.io.File("C:\\Users\\user\\prism\\payload").toURI().toURL(),
                new java.io.File("C:\\Users\\user\\prism\\asm-9.7.jar").toURI().toURL()
            };
            ClassLoader ld = new java.net.URLClassLoader(cp, ClassLoader.getSystemClassLoader());
            Class<?> c = Class.forName("prism.Transformer", true, ld);
            Object inst = c.getDeclaredConstructor().newInstance();
            transformMethod = c.getMethod("transform", String.class, byte[].class);
            transformer = inst;
        } catch (Throwable t) { /* leave null -> no transform */ }
    }
}
