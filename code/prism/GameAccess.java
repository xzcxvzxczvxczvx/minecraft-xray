package prism;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

// Reflection-based game reader driven by a Mappings profile. Two paths:
//   - test (staticPos): x/y/z are static fields on one class (throwaway Target).
//   - real client: Minecraft.getInstance().player -> (Entity)position(Vec3) -> x/y/z,
//     with deobf->obf name resolution via Mojang mappings (vanilla). Same code
//     reads any client/version; only the profile (and its mapping file) differ.
public class GameAccess {
    private final Mappings m;
    private final ClassLoader loader;
    private final MojangMappings map;   // null unless profile.useMojang

    public GameAccess(Mappings m, ClassLoader loader) throws Exception {
        this.m = m;
        this.loader = loader;
        this.map = (m != null && m.useMojang) ? MojangMappings.parseFile(m.mappingFile) : null;
    }

    // deobf -> obf helpers (identity if no Mojang map loaded)
    private String cls(String deobf)              { return map == null ? deobf : map.obfClass(deobf); }
    private String fld(String c, String f)        { return map == null ? f : map.obfField(c, f); }
    private String mtd(String c, String mth)      { return map == null ? mth : map.obfMethod(c, mth); }
    // all obf candidates for an overloaded method (identity list if no map)
    private java.util.List<String> mtdAll(String c, String mth) {
        return map == null ? java.util.Collections.singletonList(mth) : map.obfMethods(c, mth);
    }
    // Resolve an overloaded method by trying every obf candidate name against the given
    // param signature, searching up the hierarchy. Fixes overloads sharing a deobf name but
    // getting DISTINCT obf names (first-wins mtd() picks the wrong one). Returns null if none fit.
    private Method resolveOverload(Class<?> owner, String deobfClass, String deobfMethod, Class<?>... params) {
        for (String cand : mtdAll(deobfClass, deobfMethod)) {
            try { return findMethodH(owner, cand, params); } catch (NoSuchMethodException ignore) {}
        }
        return null;
    }

    /** Local player position [x, y, z]. */
    public double[] readPosition() throws Exception {
        if (m == null || !m.isFilled())
            throw new IllegalStateException("profile not filled: " + (m == null ? "null" : m.name));

        if (m.staticPos) {
            Class<?> owner = Class.forName(m.posOwnerClass.replace('/', '.'), true, loader);
            return new double[]{ dGet(owner, null, m.fx), dGet(owner, null, m.fy), dGet(owner, null, m.fz) };
        }

        // real client: walk Minecraft.getInstance().player -> position(Vec3) -> x/y/z
        Class<?> mc = forName(m.mcClass);
        Method getInstance = mc.getDeclaredMethod(mtd(m.mcClass, m.getInstanceName));
        getInstance.setAccessible(true);
        Object client = getInstance.invoke(null);
        if (client == null) throw new IllegalStateException("Minecraft.getInstance() == null");

        Object player = readField(client, fld(m.mcClass, m.playerField));   // LocalPlayer (may be null pre-world)
        if (player == null) throw new IllegalStateException("no local player (not in a world yet)");

        // position is declared on Entity (a superclass of LocalPlayer)
        Object vec = readField(player, fld(m.entityClass, m.posField));      // Vec3
        if (vec == null) throw new IllegalStateException("player.position == null");

        Class<?> vc = vec.getClass();
        return new double[]{ dGet(vc, vec, fld(m.vecClass, m.fx)),
                             dGet(vc, vec, fld(m.vecClass, m.fy)),
                             dGet(vc, vec, fld(m.vecClass, m.fz)) };
    }

    // cached hot-path handles (resolved once; the per-frame callback runs these)
    private Method giCached; private Field playerFieldCached;
    private Field posFieldCached, vpx, vpy, vpz, yawField, pitchField;

    /** The live LocalPlayer object (real-client path only). Throws if not in a world. */
    public Object localPlayer() throws Exception {
        if (giCached == null) {
            Class<?> mc = forName(m.mcClass);
            giCached = mc.getDeclaredMethod(mtd(m.mcClass, m.getInstanceName)); giCached.setAccessible(true);
            playerFieldCached = findField(mc, fld(m.mcClass, m.playerField)); playerFieldCached.setAccessible(true);
        }
        Object client = giCached.invoke(null);
        if (client == null) throw new IllegalStateException("Minecraft.getInstance() == null");
        Object player = playerFieldCached.get(client);
        if (player == null) throw new IllegalStateException("no local player (not in a world yet)");
        return player;
    }

    /** Position [x,y,z] of an already-fetched player (cached field handles). */
    public double[] positionOf(Object player) throws Exception {
        if (posFieldCached == null) {
            // resolve on the DECLARING class (Entity), not player.getClass(): obf field
            // names are short and reused across the hierarchy, so searching from the
            // derived LocalPlayer can match the wrong same-named field (e.g. an int).
            posFieldCached = findField(forName(m.entityClass), fld(m.entityClass, m.posField)); posFieldCached.setAccessible(true);
        }
        Object vec = posFieldCached.get(player);
        if (vec == null) throw new IllegalStateException("player.position == null");
        if (vpx == null) {
            Class<?> vc = vec.getClass();
            vpx = findField(vc, fld(m.vecClass, m.fx)); vpx.setAccessible(true);
            vpy = findField(vc, fld(m.vecClass, m.fy)); vpy.setAccessible(true);
            vpz = findField(vc, fld(m.vecClass, m.fz)); vpz.setAccessible(true);
        }
        return new double[]{ vpx.getDouble(vec), vpy.getDouble(vec), vpz.getDouble(vec) };
    }

    /** Rotation [yaw, pitch] in degrees (Entity.yRot / xRot; cached handles). */
    public float[] rotationOf(Object player) throws Exception {
        if (yawField == null) {
            Class<?> ec = forName(m.entityClass);   // declaring class (see positionOf note)
            yawField = findField(ec, fld(m.entityClass, m.fyaw)); yawField.setAccessible(true);
            pitchField = findField(ec, fld(m.entityClass, m.fpitch)); pitchField.setAccessible(true);
        }
        return new float[]{ yawField.getFloat(player), pitchField.getFloat(player) };
    }

    /** The Minecraft client singleton. */
    public Object minecraft() throws Exception {
        Class<?> mc = forName(m.mcClass);
        Method gi = mc.getDeclaredMethod(mtd(m.mcClass, m.getInstanceName));
        gi.setAccessible(true);
        return gi.invoke(null);
    }

    // cached camera-chain handles (resolved lazily on first call)
    private Field fGameRenderer, vX, vY, vZ, fCamPos, fCamYaw, fCamPitch;
    private Method mMainCamera;

    /** The active render Camera (Minecraft.gameRenderer.getMainCamera()). */
    private Object camera() throws Exception {
        Object mc = minecraft();
        if (fGameRenderer == null) {
            fGameRenderer = findField(mc.getClass(), fld(m.mcClass, "gameRenderer"));
            fGameRenderer.setAccessible(true);
        }
        Object gr = fGameRenderer.get(mc);
        if (mMainCamera == null) mMainCamera = noArg(gr.getClass(), mtd("net.minecraft.client.renderer.GameRenderer", "getMainCamera"));
        return mMainCamera.invoke(gr);
    }

    /** Interpolated render view [x, y, z, yaw, pitch] -- the EXACT eye AND rotation
     *  this frame is drawn with (Camera position + getYRot/getXRot). Using the
     *  camera's interpolated rotation (not the raw player tick rotation) keeps the
     *  boxes locked to the world while turning. */
    public double[] cameraView() throws Exception {
        Object cam = camera();
        if (fCamPos == null) {
            final String CAM = "net.minecraft.client.Camera";
            fCamPos = findField(cam.getClass(), fld(CAM, "position")); fCamPos.setAccessible(true);
            fCamYaw = findField(cam.getClass(), fld(CAM, "yRot")); fCamYaw.setAccessible(true);
            fCamPitch = findField(cam.getClass(), fld(CAM, "xRot")); fCamPitch.setAccessible(true);
        }
        Object vec = fCamPos.get(cam);   // interpolated render camera position (Vec3)
        if (vX == null) {
            Class<?> vc = vec.getClass();
            vX = findField(vc, fld(m.vecClass, m.fx)); vX.setAccessible(true);
            vY = findField(vc, fld(m.vecClass, m.fy)); vY.setAccessible(true);
            vZ = findField(vc, fld(m.vecClass, m.fz)); vZ.setAccessible(true);
        }
        return new double[]{ vX.getDouble(vec), vY.getDouble(vec), vZ.getDouble(vec),
                             fCamYaw.getFloat(cam), fCamPitch.getFloat(cam) };
    }

    // projection scale (1/tanHalfFovX, 1/tanHalfFovY) computed from the real FOV
    // setting + live window aspect -- RenderSystem.getProjectionMatrix() reads as
    // zero at SwapBuffers time, so we build it ourselves.
    private Field fOptions, fWindow;
    private Method mFov, mOptGet, mWinW, mWinH;

    public float[] projectionScale() throws Exception {
        Object mc = minecraft();
        if (fWindow == null) { fWindow = findField(mc.getClass(), fld(m.mcClass, "window")); fWindow.setAccessible(true); }
        Object win = fWindow.get(mc);
        if (mWinW == null) { mWinW = noArg(win.getClass(), "getWidth"); mWinH = noArg(win.getClass(), "getHeight"); }
        int w = ((Number) mWinW.invoke(win)).intValue(), h = ((Number) mWinH.invoke(win)).intValue();
        float aspect = h != 0 ? (float) w / h : 1.7778f;

        float fov = 70f;   // vertical FOV (degrees)
        try {
            if (fOptions == null) { fOptions = findField(mc.getClass(), fld(m.mcClass, "options")); fOptions.setAccessible(true); }
            Object opts = fOptions.get(mc);
            if (mFov == null) mFov = noArg(opts.getClass(), "fov");
            Object oi = mFov.invoke(opts);
            if (mOptGet == null) mOptGet = noArg(oi.getClass(), "get");
            fov = ((Number) mOptGet.invoke(oi)).floatValue();
        } catch (Throwable ignore) { /* keep 70 */ }

        float tanHalf = (float) Math.tan(Math.toRadians(fov * 0.5));
        float m11 = 1f / tanHalf;
        return new float[]{ m11 / aspect, m11 };
    }

    // True when a GUI screen is open (pause/settings/inventory) -> Minecraft.screen
    // != null. Used to hide the ESP so it doesn't draw over menus.
    private Field fScreen; private boolean fScreenResolved;
    public boolean screenOpen() throws Exception {
        Object mc = minecraft();
        if (!fScreenResolved) {
            fScreen = findField(mc.getClass(), fld(m.mcClass, "screen")); fScreen.setAccessible(true);
            fScreenResolved = true;
        }
        return fScreen.get(mc) != null;
    }

    // Force a boolean OptionInstance (e.g. Options.bobView) on/off. View bobbing
    // sways the world via a matrix our projection doesn't include, so turning it
    // off keeps the ESP boxes pixel-locked.
    public void setViewBobbing(boolean on) throws Exception {
        Object mc = minecraft();
        if (fOptions == null) { fOptions = findField(mc.getClass(), fld(m.mcClass, "options")); fOptions.setAccessible(true); }
        Object opts = fOptions.get(mc);
        Object oi = noArg(opts.getClass(), mtd("net.minecraft.client.Options", "bobView")).invoke(opts);   // OptionInstance<Boolean>
        java.lang.reflect.Method set = oi.getClass().getMethod("set", Object.class);
        set.setAccessible(true);
        set.invoke(oi, on);
    }

    // View-bob inputs [walkDist, walkDistO, bob, oBob] from the player, for
    // replicating MC's bobView() transform so ESP boxes stay locked with bobbing on.
    private Field fWalkDist, fWalkDistO, fBob, fOBob;
    public float[] bobState(Object player) throws Exception {
        if (fWalkDist == null) {
            final String ENT = "net.minecraft.world.entity.Entity";
            final String LIV = "net.minecraft.world.entity.LivingEntity";
            Class<?> ec = forName(ENT), lc = forName(LIV);   // declaring classes (see positionOf note)
            fWalkDist  = findField(ec, fld(ENT, "walkDist"));  fWalkDist.setAccessible(true);
            fWalkDistO = findField(ec, fld(ENT, "walkDistO")); fWalkDistO.setAccessible(true);
            fBob       = findField(lc, fld(LIV, "bob"));       fBob.setAccessible(true);
            fOBob      = findField(lc, fld(LIV, "oBob"));      fOBob.setAccessible(true);
        }
        return new float[]{ fWalkDist.getFloat(player), fWalkDistO.getFloat(player),
                            fBob.getFloat(player), fOBob.getFloat(player) };
    }

    // While the prism console is open: stop the player moving (release all key
    // mappings) and force any screen shut (so typing 'e'/Esc can't open inventory/
    // pause). Lets us capture typing without bytecode injection or touching chat.
    private Method mReleaseAll, mSetScreen;
    public void suppressGameInput() {
        try {
            if (mReleaseAll == null) {
                Class<?> km = Class.forName(cls("net.minecraft.client.KeyMapping").replace('/', '.'), false, loader);
                mReleaseAll = km.getMethod("releaseAll");
            }
            mReleaseAll.invoke(null);
            Object mc = minecraft();
            if (mSetScreen == null) {
                for (Method mm : mc.getClass().getMethods())
                    if (mm.getName().equals("setScreen") && mm.getParameterCount() == 1) { mSetScreen = mm; break; }
            }
            if (mSetScreen != null) mSetScreen.invoke(mc, new Object[]{ null });
        } catch (Throwable ignore) {}
    }

    // Raw GLFW key state via the game window handle -> lets the in-frame settings
    // menu read input without touching MC's input system.
    private Method mGlfwGetKey; private long winHandle; private boolean keyResolved, keyErrLogged;
    public boolean keyDown(int glfwKey) {
        try {
            if (!keyResolved) {
                Class<?> glfw = Class.forName("org.lwjgl.glfw.GLFW", false, loader);
                mGlfwGetKey = glfw.getMethod("glfwGetKey", long.class, int.class);
                // the render thread's current GL context IS the MC window handle
                winHandle = ((Number) glfw.getMethod("glfwGetCurrentContext").invoke(null)).longValue();
                if (winHandle == 0L) return false;   // context not current yet; retry next frame
                keyResolved = true;
                Client.log("prism: key input ready (handle=" + winHandle + ")");
            }
            return ((Number) mGlfwGetKey.invoke(null, winHandle, glfwKey)).intValue() == 1; // GLFW_PRESS
        } catch (Throwable t) {
            if (!keyErrLogged) { keyErrLogged = true; Client.log("prism: keyDown FAILED -> " + t); }
            return false;
        }
    }

    // ---- player control (write side; raw primitives the humanizer drives) ----
    // Drive the camera by writing the player's rotation fields directly. The render
    // camera reads the player's (interpolated) yRot/xRot, so this turns the view; the
    // network layer sends the new rotation like a real mouse turn. We write yRot/xRot
    // only -- the game copies yRot->yRotO at tick start, so leaving the O fields lets
    // a small per-tick step interpolate smoothly (the humanizer makes the steps small).
    private Field fcYaw, fcPitch;
    public void setRotation(Object player, float yaw, float pitch) throws Exception {
        pitch = Math.max(-90f, Math.min(90f, pitch));
        if (fcYaw == null) {
            Class<?> ec = forName(m.entityClass);   // declaring class (see positionOf note)
            fcYaw = findField(ec, fld(m.entityClass, m.fyaw)); fcYaw.setAccessible(true);
            fcPitch = findField(ec, fld(m.entityClass, m.fpitch)); fcPitch.setAccessible(true);
        }
        fcYaw.setFloat(player, yaw);
        fcPitch.setFloat(player, pitch);
    }

    // Force a movement KeyMapping down/up by flipping the game's INTERNAL key state
    // (Options.key* -> KeyMapping.setDown). This is how ghost clients move the player
    // without synthesizing OS input: KeyboardInput.tick() reads isDown() each tick.
    // deobfField is the Options field name (keyUp/keyDown/keyLeft/keyRight/keyJump/
    // keyShift/keySprint/keyAttack/keyUse).
    private Field fcOptions; private Method mSetDown;
    private final java.util.Map<String,Object> keyCache = new java.util.HashMap<>();
    public void setKey(String deobfField, boolean down) throws Exception {
        Object mc = minecraft();
        if (fcOptions == null) { fcOptions = findField(mc.getClass(), fld(m.mcClass, "options")); fcOptions.setAccessible(true); }
        Object opts = fcOptions.get(mc);
        Object km = keyCache.get(deobfField);
        if (km == null) {
            Field kf = findField(opts.getClass(), fld("net.minecraft.client.Options", deobfField)); kf.setAccessible(true);
            km = kf.get(opts); keyCache.put(deobfField, km);
        }
        if (mSetDown == null) {
            Class<?> kmc = forName("net.minecraft.client.KeyMapping");
            mSetDown = kmc.getDeclaredMethod(mtd("net.minecraft.client.KeyMapping", "setDown"), boolean.class);
            mSetDown.setAccessible(true);
        }
        mSetDown.invoke(km, down);
    }

    // Clear (or set) the creative FLYING ability flag. A creative player with abilities.flying=true
    // never falls even when standing, so the gravity-based dig-down can't drop the body into the
    // mined hole. We resolve player.abilities (Player field) -> Abilities.flying and write it on the
    // main thread; next physics tick applies gravity. Resolve fields on their DECLARING classes.
    private Field fAbilities, fFlying;
    public void setFlying(Object player, boolean flying) throws Exception {
        if (fAbilities == null) {
            Class<?> pc = forName("net.minecraft.world.entity.player.Player");
            fAbilities = findField(pc, fld("net.minecraft.world.entity.player.Player", "abilities"));
            fAbilities.setAccessible(true);
        }
        Object ab = fAbilities.get(player);
        if (ab == null) return;
        if (fFlying == null) {
            fFlying = findField(ab.getClass(), fld("net.minecraft.world.entity.player.Abilities", "flying"));
            fFlying.setAccessible(true);
        }
        final Object fab = ab; final boolean fv = flying;
        runOnMain(() -> { try { fFlying.setBoolean(fab, fv); } catch (Throwable ignore) {} });
    }

    // Set the player's position directly (Entity.setPos updates pos + bounding box). The humanizer's
    // positioning glide drives this -> deterministic arrival (no physics drift/wedge) with humanized
    // sub-stepping. On the integrated/own server the move is accepted.
    // Teleport by writing a FRESH Vec3 into the player's `position` field -- the same field
    // positionOf reads, so resolution is already proven. Entity has ~14 (double,double,double)
    // methods and the Mojang map mis-identifies which obf name is setPos (it picked `b`, which
    // does NOT move the player), so we avoid method-name guessing entirely. Vec3 is immutable,
    // hence a new instance. Must run on the MAIN thread (the game loop owns the player).
    private java.lang.reflect.Constructor<?> vecCtor;
    public void setPosition(Object entity, double x, double y, double z) throws Exception {
        Object cur = positionOf(entity) != null ? posFieldCached.get(entity) : null;  // ensures posFieldCached resolved
        if (vecCtor == null) {
            Class<?> vc = (cur != null ? cur.getClass() : forName(m.vecClass));
            vecCtor = vc.getDeclaredConstructor(double.class, double.class, double.class);
            vecCtor.setAccessible(true);
        }
        final Object newVec = vecCtor.newInstance(x, y, z);
        final Object fe = entity;
        runOnMain(() -> { try { posFieldCached.set(fe, newVec); } catch (Throwable ignore) {} });
    }

    // Coordinate break (packet-style): break the block at (x,y,z) via the game's own
    // MultiPlayerGameMode.destroyBlock(BlockPos). The coordinate is in the call, so it does NOT
    // depend on the crosshair pointing at the block (no aim/drift -> no "stuck breaking"); the
    // method sends the player-action packet itself. Creative = instant break in one call; survival
    // = one tick of progress per call (caller loops). Server still enforces ~reach. Main-thread only.
    private Field fGameMode; private Method mDestroyBlock; private java.lang.reflect.Constructor<?> blockPosCtor;
    public void breakBlock(int x, int y, int z) throws Exception {
        Object mc = minecraft();
        if (fGameMode == null) {
            fGameMode = findField(mc.getClass(), fld("net.minecraft.client.Minecraft", "gameMode"));
            fGameMode.setAccessible(true);
        }
        Object gm = fGameMode.get(mc);
        if (gm == null) return;
        if (blockPosCtor == null) {
            blockPosCtor = forName("net.minecraft.core.BlockPos").getDeclaredConstructor(int.class, int.class, int.class);
            blockPosCtor.setAccessible(true);
        }
        if (mDestroyBlock == null) {
            mDestroyBlock = resolveOverload(forName("net.minecraft.client.multiplayer.MultiPlayerGameMode"),
                    "net.minecraft.client.multiplayer.MultiPlayerGameMode", "destroyBlock",
                    forName("net.minecraft.core.BlockPos"));
            if (mDestroyBlock == null) throw new NoSuchMethodException("MultiPlayerGameMode.destroyBlock(BlockPos)");
        }
        final Object pos = blockPosCtor.newInstance(x, y, z);
        final Object fgm = gm;
        runOnMain(() -> { try { mDestroyBlock.invoke(fgm, pos); } catch (Throwable ignore) {} });
    }

    // Coordinate place: place the held block against the face `dirIdx` of the existing block (cx,cy,cz),
    // i.e. into the neighbouring cell on that side. Drives MultiPlayerGameMode.useItemOn(LocalPlayer,
    // InteractionHand, BlockHitResult) with a hand-built hit result (no aiming, like breakBlock). The
    // held hotbar item must be a placeable block (creative: have e.g. cobble selected). Direction enum
    // order is DOWN,UP,NORTH,SOUTH,WEST,EAST -> dirIdx 1 = UP. Main-thread only.
    private Method mUseItemOn; private java.lang.reflect.Constructor<?> blockHitCtor;
    private Object[] dirConsts, handConsts;
    public void placeAgainst(int cx, int cy, int cz, int dirIdx, double hx, double hy, double hz) throws Exception {
        Object mc = minecraft();
        if (fGameMode == null) { fGameMode = findField(mc.getClass(), fld("net.minecraft.client.Minecraft", "gameMode")); fGameMode.setAccessible(true); }
        Object gm = fGameMode.get(mc);
        Object player = localPlayer();
        if (gm == null || player == null) return;
        if (blockPosCtor == null) { blockPosCtor = forName("net.minecraft.core.BlockPos").getDeclaredConstructor(int.class,int.class,int.class); blockPosCtor.setAccessible(true); }
        if (vecCtor == null) {
            Object curv = posFieldCached != null ? posFieldCached.get(player) : null;
            Class<?> vc = curv != null ? curv.getClass() : forName(m.vecClass);
            vecCtor = vc.getDeclaredConstructor(double.class,double.class,double.class); vecCtor.setAccessible(true);
        }
        if (dirConsts == null) dirConsts = forName("net.minecraft.core.Direction").getEnumConstants();
        if (handConsts == null) handConsts = forName("net.minecraft.world.InteractionHand").getEnumConstants();
        if (blockHitCtor == null) {
            blockHitCtor = forName("net.minecraft.world.phys.BlockHitResult").getDeclaredConstructor(
                    forName(m.vecClass), forName("net.minecraft.core.Direction"),
                    forName("net.minecraft.core.BlockPos"), boolean.class);
            blockHitCtor.setAccessible(true);
        }
        if (mUseItemOn == null) {
            // match by exact param TYPES (obf single-letter names collide -> by-count picks wrong overload)
            mUseItemOn = resolveOverload(forName("net.minecraft.client.multiplayer.MultiPlayerGameMode"),
                    "net.minecraft.client.multiplayer.MultiPlayerGameMode", "useItemOn",
                    forName("net.minecraft.client.player.LocalPlayer"),
                    forName("net.minecraft.world.InteractionHand"),
                    forName("net.minecraft.world.phys.BlockHitResult"));
            if (mUseItemOn == null) throw new NoSuchMethodException("MultiPlayerGameMode.useItemOn(LocalPlayer,InteractionHand,BlockHitResult)");
        }
        final Object hit = blockHitCtor.newInstance(vecCtor.newInstance(hx, hy, hz), dirConsts[dirIdx], blockPosCtor.newInstance(cx, cy, cz), false);
        final Object fgm = gm, fpl = player, fhand = handConsts[0];   // MAIN_HAND
        runOnMain(() -> { try { mUseItemOn.invoke(fgm, fpl, fhand, hit); } catch (Throwable ignore) {} });
    }

    // Creative: put a stack of COBBLESTONE in the currently-selected hotbar slot so the bot has a
    // throwaway block to pillar with. Uses MultiPlayerGameMode.handleCreativeModeItemAdd(ItemStack,slot)
    // which sets it client-side AND sends the creative-set packet (so the server agrees -> placement is
    // accepted). Hotbar slot N maps to container slot 36+N. No-op outside creative (server rejects).
    private Field fInventory, fSelected; private Object cobbleItem;
    private java.lang.reflect.Constructor<?> itemStackCtor; private Method mCreativeAdd;
    public void giveHeldBlock() throws Exception {
        Object mc = minecraft();
        if (fGameMode == null) { fGameMode = findField(mc.getClass(), fld("net.minecraft.client.Minecraft", "gameMode")); fGameMode.setAccessible(true); }
        Object gm = fGameMode.get(mc);
        Object player = localPlayer();
        if (gm == null || player == null) return;
        if (fInventory == null) {
            fInventory = findField(forName("net.minecraft.world.entity.player.Player"), fld("net.minecraft.world.entity.player.Player", "inventory"));
            fInventory.setAccessible(true);
        }
        Object inv = fInventory.get(player);
        if (fSelected == null) {
            fSelected = findField(inv.getClass(), fld("net.minecraft.world.entity.player.Inventory", "selected"));
            fSelected.setAccessible(true);
        }
        int sel = fSelected.getInt(inv);
        if (cobbleItem == null) {
            Field f = forName("net.minecraft.world.item.Items").getDeclaredField(fld("net.minecraft.world.item.Items", "COBBLESTONE"));
            f.setAccessible(true); cobbleItem = f.get(null);
        }
        if (itemStackCtor == null) {
            itemStackCtor = forName("net.minecraft.world.item.ItemStack").getDeclaredConstructor(forName("net.minecraft.world.level.ItemLike"), int.class);
            itemStackCtor.setAccessible(true);
        }
        if (mCreativeAdd == null) {
            // match by exact param TYPES (ItemStack, int) -- by-count collided with another 'a' method
            mCreativeAdd = resolveOverload(forName("net.minecraft.client.multiplayer.MultiPlayerGameMode"),
                    "net.minecraft.client.multiplayer.MultiPlayerGameMode", "handleCreativeModeItemAdd",
                    forName("net.minecraft.world.item.ItemStack"), int.class);
            if (mCreativeAdd == null) throw new NoSuchMethodException("MultiPlayerGameMode.handleCreativeModeItemAdd(ItemStack,int)");
        }
        final Object stack = itemStackCtor.newInstance(cobbleItem, 64);
        final Object fgm = gm; final int slot = 36 + sel;
        final Throwable[] err = new Throwable[1];
        runOnMain(() -> { try { mCreativeAdd.invoke(fgm, stack, slot); } catch (Throwable e) { err[0] = e; } });
        Thread.sleep(150);
        Client.log("prism give: cobble -> hotbar slot " + sel + " (container " + slot + ") via " + mCreativeAdd.getName()
                + (err[0] != null ? " THREW " + err[0] : " ok"));
    }

    // ---- one-shot move diagnostic: prove the local player can be teleported, with full logging.
    // Logs every setPos obf candidate + the one that resolves, pos before/after, and any throw
    // (NOTHING swallowed). Gated by config (move.diag). This is the isolated test the blocker needs.
    public void moveDiag() {
        Thread t = new Thread(() -> {
            try {
                Object player = null;
                for (int i = 0; i < 200 && player == null; i++) {
                    try { player = localPlayer(); } catch (Throwable e) { player = null; Thread.sleep(100); }
                }
                if (player == null) { Client.log("prism movediag: no player after 20s, abort"); return; }

                java.util.List<String> cands = mtdAll("net.minecraft.world.entity.Entity", "setPos");
                Client.log("prism movediag: setPos obf candidates = " + cands);
                Method ddd = resolveOverload(forName(m.entityClass), "net.minecraft.world.entity.Entity", "setPos",
                                             double.class, double.class, double.class);
                Client.log("prism movediag: resolved setPos(ddd) -> " + (ddd == null ? "NONE" : ddd.getName()));

                // GROUND TRUTH: enumerate the Entity class's real ddd-signature methods + what 'b' actually is.
                Class<?> ec = forName(m.entityClass);
                Client.log("prism movediag: player class = " + player.getClass().getName() + " | entityClass = " + ec.getName());
                for (Class<?> k = player.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
                    for (Method mm : k.getDeclaredMethods()) {
                        Class<?>[] pt = mm.getParameterTypes();
                        boolean is3d = pt.length == 3 && pt[0] == double.class && pt[1] == double.class && pt[2] == double.class;
                        boolean named = cands.contains(mm.getName());
                        if (is3d || named)
                            Client.log("prism movediag:   " + k.getSimpleName() + "." + mm.getName() + "(" + paramSig(pt) + ")");
                    }
                }

                double[] p0 = positionOf(player);
                Client.log(String.format("prism movediag: pos BEFORE [%.2f,%.2f,%.2f]", p0[0], p0[1], p0[2]));
                final double tx = p0[0] + 5, ty = p0[1], tz = p0[2];

                // (A) DIRECT field write from THIS (background) thread, read back immediately (no tick gap).
                Object vc = positionOf(player) != null ? posFieldCached.get(player) : null;
                java.lang.reflect.Constructor<?> ctor = vc.getClass().getDeclaredConstructor(double.class, double.class, double.class);
                ctor.setAccessible(true);
                posFieldCached.set(player, ctor.newInstance(tx, ty, tz));
                double[] pa = positionOf(player);
                Client.log(String.format("prism movediag: (A) direct field write -> read-back [%.2f,%.2f,%.2f] %s",
                        pa[0], pa[1], pa[2], Math.abs(pa[0]-tx) < 0.5 ? "STUCK-in-field" : "field-did-not-take"));

                // (B) main-thread write with a sentinel proving the Runnable actually executes.
                final boolean[] ran = {false};
                final String[] thr = {"?"};
                final Object fvec = ctor.newInstance(tx, ty + 0, tz);
                final Object fpl = player;
                runOnMain(() -> { ran[0] = true; thr[0] = Thread.currentThread().getName();
                                  try { posFieldCached.set(fpl, fvec); } catch (Throwable ignore) {} });
                Thread.sleep(300);
                Client.log("prism movediag: (B) runOnMain ran=" + ran[0] + " thread=" + thr[0]);
                double[] p1 = positionOf(localPlayer());
                double moved = Math.hypot(p1[0] - p0[0], p1[2] - p0[2]);
                Client.log(String.format("prism movediag: pos AFTER setPos-fieldwrite [%.2f,%.2f,%.2f] moved=%.2f -> %s",
                        p1[0], p1[1], p1[2], moved, moved > 1.0 ? "MOVED" : "NO MOVEMENT"));
                // Re-read a beat later to see whether physics/anti-cheat snapped it back.
                Thread.sleep(700);
                double[] p2 = positionOf(localPlayer());
                double held = Math.hypot(p2[0] - tx, p2[2] - tz);
                Client.log(String.format("prism movediag: pos +1s [%.2f,%.2f,%.2f] (%s the teleport)",
                        p2[0], p2[1], p2[2], held < 1.5 ? "HELD" : "snapped back from"));
                Client.log("prism movediag: DONE");
            } catch (Throwable e) { Client.log("prism movediag threw: " + e); }
        }, "prism-movediag");
        t.setDaemon(true); t.start();
    }

    // Schedule a Runnable on Minecraft's main thread via its Executor.execute (name not obfuscated --
    // it's the java.util.concurrent.Executor interface method).
    private Method mExecute;
    public void runOnMain(Runnable r) throws Exception {
        Object mc = minecraft();
        if (mExecute == null) { mExecute = mc.getClass().getMethod("execute", Runnable.class); mExecute.setAccessible(true); }
        mExecute.invoke(mc, r);
    }
    private static String paramSig(Class<?>[] pt) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pt.length; i++) { if (i > 0) sb.append(','); sb.append(pt[i].getSimpleName()); }
        return sb.toString();
    }
    private static Method findMethodH(Class<?> c, String name, Class<?>... params) throws NoSuchMethodException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try { Method mm = k.getDeclaredMethod(name, params); mm.setAccessible(true); return mm; }
            catch (NoSuchMethodException ignore) {}
        }
        throw new NoSuchMethodException(name + "(" + params.length + " params) in " + c.getName());
    }

    private static Method noArg(Class<?> c, String name) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try { Method mm = k.getDeclaredMethod(name); mm.setAccessible(true); return mm; }
            catch (NoSuchMethodException ignore) {}
        }
        throw new RuntimeException("no no-arg method " + name + " on " + c.getName());
    }

    private Class<?> forName(String deobf) throws Exception {
        return Class.forName(cls(deobf).replace('/', '.'), false, loader);
    }

    // read an instance field by (obf) name, searching up the class hierarchy
    private static Object readField(Object inst, String obfName) throws Exception {
        Field f = findField(inst.getClass(), obfName);
        f.setAccessible(true);
        return f.get(inst);
    }
    private static double dGet(Class<?> c, Object inst, String obfName) throws Exception {
        Field f = findField(c, obfName);
        f.setAccessible(true);
        return f.getDouble(inst);
    }
    private static Field findField(Class<?> c, String name) throws NoSuchFieldException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try { return k.getDeclaredField(name); } catch (NoSuchFieldException ignore) {}
        }
        throw new NoSuchFieldException(name + " (searched hierarchy of " + c.getName() + ")");
    }
}
