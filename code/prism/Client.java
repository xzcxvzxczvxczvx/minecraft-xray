package prism;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

// prism client entry. Detects the runtime: throwaway Target (test), or a real
// client whose game classes live in some classloader. For deobfuscated clients
// (Lunar exposes readable net.minecraft.* names in its Genesis loader), we read
// straight through that loader with the lunar profile. Vanilla (obf) support
// uses the system loader + Mojang mappings.
public class Client {

    public void start() {
        Log.reset();
        Log.info("prism.Client.start (fresh inject)");
        // GlBridge lives in the persistent system loader, so its cached ASM Transformer
        // survives injects -> a fresh inject would keep running stale transform code.
        // Null the cache (reflectively, it's private) so the next retransform reloads
        // prism.Transformer from disk. RenderHook/Client already reload via the fresh
        // payload child loader each inject; only the GlBridge-held transformer is sticky.
        try {
            for (String fld : new String[]{"transformer", "transformMethod"}) {
                java.lang.reflect.Field f = GlBridge.class.getDeclaredField(fld);
                f.setAccessible(true); f.set(null, null);
            }
            log("prism: reset GlBridge transformer cache");
        } catch (Throwable t) { log("prism: transformer cache reset failed: " + t); }

        // hot-reload: stop whatever a previous inject started (kill its threads /
        // windows) so this fresh inject's code replaces it WITHOUT a game restart.
        int hadStops = GlBridge.activeStops.size();
        GlBridge.stopAllPrevious();
        if (hadStops > 0) log("prism: stopped " + hadStops + " previous component(s) (hot-reload)");

        // test path: throwaway Target with static x/y/z
        if (classPresent("Target", getClass().getClassLoader())) {
            readAndLog(Mappings.get("test"), getClass().getClassLoader());
            return;
        }

        // real client: recon, then find the loader that has Minecraft
        try { Recon.run(); } catch (Throwable t) { log("recon failed: " + t); }

        ClassLoader gl = findGameLoader();
        if (gl == null) {
            // Not a deobfuscated (Lunar) client -> try obfuscated vanilla by its obf
            // Minecraft class name. This is the headless test path (auth-free vanilla).
            if (startVanilla()) return;
            log("prism: no classloader exposing net.minecraft.client.Minecraft");
            return;
        }

        // LUNAR (deobf). Menu is driven by gl_overlay frameCb (NOT a JVMTI Gui rewrite,
        // which crashes Lunar's mixin-saturated Gui). gameLoader for GLFW input.
        RenderHook.gameLoader = gl;
        Log.info("lunar env: menu via frameCb (no Gui retransform)");

        // DIAG: dump Gui's render-ish methods so we can match the bytecode hook target
        try {
            Class<?> gui = Class.forName("net.minecraft.client.gui.Gui", false, gl);
            for (java.lang.reflect.Method mm : gui.getDeclaredMethods()) {
                String ps = java.util.Arrays.toString(java.util.Arrays.stream(mm.getParameterTypes())
                        .map(Class::getName).toArray());
                if (mm.getName().equals("extractRenderState") || mm.getName().equals("render"))
                    log("DIAG Gui ENTRY: " + mm.getName() + " params=" + ps);
            }
            // does the graphics/extractor object expose fill + drawString for our HUD draw?
            Class<?> gge = Class.forName("net.minecraft.client.gui.GuiGraphicsExtractor", false, gl);
            for (java.lang.reflect.Method mm : gge.getMethods()) {
                String n = mm.getName();
                if (n.equals("fill") || n.equals("drawString") || n.equals("blit"))
                    log("DIAG GGE method: " + n + " params=" + java.util.Arrays.toString(
                            java.util.Arrays.stream(mm.getParameterTypes()).map(Class::getSimpleName).toArray()));
            }
        } catch (Throwable t) { log("DIAG Gui dump failed: " + t); }

        // Lunar exposes deobf Mojang names -> lunar profile read through its loader
        Mappings prof = Mappings.get("lunar-1.21");
        readAndLog(prof, gl);

        // Phase 1c: start ESP views per settings (independent toggles).
        Config cfg = Config.load();
        if (prof != null && prof.isFilled() && !prof.staticPos) {
            // in-frame GL renderer drives both the boxes and the fullscreen radar
            final Boxes boxes = (cfg.boxes || cfg.minimap) ? new Boxes(prof, gl, cfg) : null;
            final Esp   esp   = cfg.minimapWindow ? new Esp(prof, gl, cfg) : null;
            if (boxes != null) boxes.start();
            if (esp != null)   esp.start();
            if (boxes == null && esp == null) log("prism ESP: all views disabled");
            // menu via frameCb: chain after whatever Boxes registered (its projector),
            // so both the ESP and the menu tick each frame off the same render-loop hook.
            // Pass the SAME cfg the ESP uses -> menu toggles drive the ESP live.
            RenderHook.arm(cfg);
            final Runnable prevFrame = GlBridge.frameCb;
            GlBridge.frameCb = () -> { if (prevFrame != null) prevFrame.run(); RenderHook.tick(); };
            // register hot-reload stop for the next inject (one per component, all tracked)
            if (boxes != null) GlBridge.register(boxes::stop);
            if (esp != null)   GlBridge.register(esp::stop);
            GlBridge.register(() -> { GlBridge.frameCb = null; RenderHook.stop(); });
        }
    }

    private void readAndLog(Mappings m, ClassLoader loader) {
        StringBuilder sb = new StringBuilder("prism: profile=" + (m == null ? "?" : m.name)
                + " loader=" + Recon.id(loader));
        if (m == null || !m.isFilled()) { sb.append(" (profile not filled)"); log(sb.toString()); return; }
        try {
            GameAccess ga = new GameAccess(m, loader);
            double[] p = ga.readPosition();
            sb.append(String.format(" pos X=%.3f Y=%.3f Z=%.3f", p[0], p[1], p[2]));
            if (!m.staticPos) {
                World w = new World(m, loader);
                List<int[]> ores = w.scanOres((int) p[0], (int) p[1], (int) p[2], 16);
                sb.append("; X-ray: " + ores.size() + " ores within 16 (" + w.oreTypeCount() + " types)");
                for (int i = 0; i < Math.min(ores.size(), 6); i++) {
                    int[] o = ores.get(i);
                    sb.append(String.format(" [%d,%d,%d]", o[0], o[1], o[2]));
                }
            }
        } catch (Throwable t) {
            sb.append(" read failed: " + t);
        }
        log(sb.toString());
    }

    // Headless vanilla path: obfuscated 1.21.11 client. Find the obf game loader,
    // resolve game classes through the Mojang map (vanilla-1.21 profile), and start
    // the SAME ESP + menu the Lunar path runs. Only the profile (obf names via the
    // Mojang client.txt) differs; Boxes/World/Esp/HudMenu code is shared.
    private boolean startVanilla() {
        final String OBF_MC = "gfj";   // Mojang 1.21.11: Minecraft=gfj
        ClassLoader gl = findLoaderFor(OBF_MC);
        if (gl == null) { Log.info("vanilla: obf Minecraft '" + OBF_MC + "' not found in any loader"); return false; }
        RenderHook.gameLoader = gl;
        Log.info("vanilla env: obf Minecraft found, resolving via Mojang map");

        Mappings prof = Mappings.get("vanilla-1.21");
        readAndLog(prof, gl);   // sanity: pos + X-ray ore count through the map

        Config cfg = Config.load();
        if (prof != null && prof.isFilled() && !prof.staticPos) {
            final Boxes boxes = (cfg.boxes || cfg.minimap) ? new Boxes(prof, gl, cfg) : null;
            final Esp   esp   = cfg.minimapWindow ? new Esp(prof, gl, cfg) : null;
            if (boxes != null) boxes.start();
            if (esp != null)   esp.start();
            if (boxes == null && esp == null) log("prism ESP: all views disabled");
            // menu via frameCb, chained after Boxes' projector; shares cfg -> toggles live
            RenderHook.arm(cfg);
            final Runnable prevFrame = GlBridge.frameCb;
            GlBridge.frameCb = () -> { if (prevFrame != null) prevFrame.run(); RenderHook.tick(); };
            if (boxes != null) GlBridge.register(boxes::stop);
            if (esp != null)   GlBridge.register(esp::stop);
            GlBridge.register(() -> { GlBridge.frameCb = null; RenderHook.stop(); });
            // Phase 1d: player control. The humanizer is the only thing that moves the
            // real player; gated self-test proves the primitives work end-to-end.
            if (cfg.controlTest || cfg.navTest || cfg.mineTest || cfg.pathTest || cfg.autoMineTest || cfg.autoMineCampaign || cfg.oreCensus || cfg.goapTest || cfg.moveDiag || cfg.pillarTest) {
                try {
                    if (cfg.moveDiag) {
                        GameAccess gad = new GameAccess(prof, gl);
                        gad.moveDiag();
                        log("prism: move diagnostic launched");
                    }
                    Humanizer hz = new Humanizer(prof, gl);
                    hz.start(); GlBridge.register(hz::stop);
                    log("prism: control humanizer started");
                    if (cfg.controlTest) { hz.selfTest(); log("prism: control self-test launched"); }
                    if (cfg.navTest || cfg.pathTest || cfg.pillarTest) {
                        Navigator nav = new Navigator(hz, prof, gl);
                        GlBridge.register(nav::stop);
                        if (cfg.navTest)  { nav.selfTest(cfg.navOffX, cfg.navOffZ); log("prism: nav self-test launched (offset " + cfg.navOffX + "," + cfg.navOffZ + ")"); }
                        if (cfg.pathTest) { nav.pathTest(cfg.navOffX, cfg.navOffZ); log("prism: A* path self-test launched (offset " + cfg.navOffX + "," + cfg.navOffZ + ")"); }
                        if (cfg.pillarTest) { nav.pillarTest(cfg.pillarLevels); log("prism: pillar self-test launched (" + cfg.pillarLevels + " levels)"); }
                    }
                    if (cfg.mineTest) {
                        Miner miner = new Miner(hz, prof, gl);
                        GlBridge.register(miner::stop);
                        miner.selfTest();
                        log("prism: mine self-test launched");
                    }
                    if (cfg.autoMineTest || cfg.autoMineCampaign || cfg.oreCensus) {
                        AutoMiner am = new AutoMiner(hz, prof, gl);
                        GlBridge.register(am::stop);
                        if (cfg.oreCensus) { am.census(cfg.oreCensusChunkR); log("prism: ore census launched (chunkR " + cfg.oreCensusChunkR + ")"); }
                        if (cfg.autoMineTest && !cfg.autoMineOre.isEmpty()) { am.selfTestOre(cfg.autoMineOre, cfg.autoMineScan); log("prism: auto-miner targeting " + cfg.autoMineOre); }
                        else if (cfg.autoMineTest) { am.selfTest(cfg.autoMineScan); log("prism: auto-miner self-test launched (scan " + cfg.autoMineScan + ")"); }
                        if (cfg.autoMineCampaign) { am.campaign(cfg, cfg.autoMineCampaignN, cfg.autoMineScan); log("prism: auto-miner CAMPAIGN launched (" + cfg.autoMineCampaignN + " tests)"); }
                    }
                    if (cfg.goapTest) {
                        GoapAgent goap = new GoapAgent(hz, prof, gl, cfg.autoMineScan);
                        GlBridge.register(goap::stop);
                        goap.run(cfg.goapGoal);
                        log("prism: GOAP agent launched (goal " + cfg.goapGoal + ")");
                    }
                } catch (Throwable t) { log("prism: humanizer/nav/mine start failed: " + t); }
            }
        } else {
            // profile not filled (no mapping file?) -> at least demo the menu
            RenderHook.arm(cfg);
            GlBridge.frameCb = RenderHook::tick;
            GlBridge.register(() -> { GlBridge.frameCb = null; RenderHook.stop(); });
            Log.warn("vanilla: profile not usable, menu-only (no ESP)");
        }
        return true;
    }

    // first classloader (Render thread preferred) that can load the given class name
    private ClassLoader findLoaderFor(String className) {
        for (Thread t : Thread.getAllStackTraces().keySet())
            if (t.getName().contains("Render")) {
                ClassLoader cl = t.getContextClassLoader();
                if (classPresent(className, cl)) return cl;
            }
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            ClassLoader cl = t.getContextClassLoader();
            if (classPresent(className, cl)) return cl;
        }
        return null;
    }

    // the classloader that can load net.minecraft.client.Minecraft (Render thread first)
    private ClassLoader findGameLoader() {
        for (Thread t : Thread.getAllStackTraces().keySet())
            if (t.getName().contains("Render")) {
                ClassLoader cl = t.getContextClassLoader();
                if (classPresent("net.minecraft.client.Minecraft", cl)) return cl;
            }
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            ClassLoader cl = t.getContextClassLoader();
            if (classPresent("net.minecraft.client.Minecraft", cl)) return cl;
        }
        return null;
    }

    private boolean classPresent(String name, ClassLoader cl) {
        try { Class.forName(name, false, cl); return true; }
        catch (Throwable t) { return false; }
    }

    static void log(String s) {
        try {
            Files.writeString(Path.of("C:\\Users\\user\\prism\\prism_payload.txt"),
                s + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignore) {}
    }
}
