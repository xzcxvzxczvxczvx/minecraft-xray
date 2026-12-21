package prism;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// X-ray world reader (Phase 1b). Resolves the validated access path
//   Minecraft.getInstance().level -> getBlockState(BlockPos) -> getBlock()
// (classes/fields via Mojang mappings, methods by signature) and scans a cube
// around a center for blocks matching an ore set built from Blocks.* statics.
// Same code for any client/version -- only the profile + mapping file change.
public class World {
    private final Mappings m;
    private final ClassLoader loader;
    private final MojangMappings map;

    private Class<?> mcClass, blockPosClass;
    private Method getInstance, getBlockState, getBlock;
    private Field levelField;
    private Constructor<?> blockPosCtor;
    private Object mutPos; private Method mutSet;    // reused mutable BlockPos
    private Map<Object, Integer> oreColor;   // Block instance -> 0xRRGGBB tag for ESP

    // common ore blocks (deobf field names on net.minecraft.world.level.block.Blocks)
    static final String[] ORE_FIELDS = {
        "DIAMOND_ORE","DEEPSLATE_DIAMOND_ORE","IRON_ORE","DEEPSLATE_IRON_ORE",
        "GOLD_ORE","DEEPSLATE_GOLD_ORE","EMERALD_ORE","DEEPSLATE_EMERALD_ORE",
        "REDSTONE_ORE","DEEPSLATE_REDSTONE_ORE","LAPIS_ORE","DEEPSLATE_LAPIS_ORE",
        "COPPER_ORE","DEEPSLATE_COPPER_ORE","COAL_ORE","DEEPSLATE_COAL_ORE",
        "NETHER_GOLD_ORE","NETHER_QUARTZ_ORE","ANCIENT_DEBRIS"
    };

    // ESP color per ore (the deepslate variant shares its base color)
    static int colorFor(String ore) {
        if (ore.contains("DIAMOND"))  return 0x4AEDD9;
        if (ore.contains("EMERALD"))  return 0x17DD62;
        if (ore.contains("GOLD"))     return 0xFCEE4B;
        if (ore.contains("IRON"))     return 0xD8AF93;
        if (ore.contains("REDSTONE")) return 0xFF3030;
        if (ore.contains("LAPIS"))    return 0x1A55C4;
        if (ore.contains("COPPER"))   return 0xE0734D;
        if (ore.contains("COAL"))     return 0x444444;
        if (ore.contains("QUARTZ"))   return 0xE8E0D5;
        if (ore.contains("DEBRIS"))   return 0x8B5A2B;
        return 0xFFFFFF;
    }

    private final String[] oreFilter;   // lowercase tokens; null/empty = all ores

    public World(Mappings m, ClassLoader loader) throws Exception { this(m, loader, null); }

    public World(Mappings m, ClassLoader loader, String[] oreFilter) throws Exception {
        this.m = m; this.loader = loader; this.oreFilter = oreFilter;
        this.map = m.useMojang ? MojangMappings.parseFile(m.mappingFile) : null;
        resolve();
    }

    private boolean wanted(String ore) {
        if (oreFilter == null || oreFilter.length == 0) return true;
        String lo = ore.toLowerCase();
        for (String tok : oreFilter) if (!tok.isEmpty() && lo.contains(tok)) return true;
        return false;
    }

    private String cls(String d)        { return map == null ? d : map.obfClass(d); }
    private String fld(String c, String f){ return map == null ? f : map.obfField(c, f); }
    private String mtd(String c, String x){ return map == null ? x : map.obfMethod(c, x); }
    private Class<?> fn(String deobf) throws Exception { return Class.forName(cls(deobf).replace('/', '.'), false, loader); }

    private void resolve() throws Exception {
        mcClass = fn("net.minecraft.client.Minecraft");
        Class<?> clientLevel = fn("net.minecraft.client.multiplayer.ClientLevel");
        Class<?> blockState  = fn("net.minecraft.world.level.block.state.BlockState");
        Class<?> block       = fn("net.minecraft.world.level.block.Block");
        Class<?> blocks      = fn("net.minecraft.world.level.block.Blocks");
        blockPosClass        = fn("net.minecraft.core.BlockPos");

        getInstance = mcClass.getDeclaredMethod(mtd("net.minecraft.client.Minecraft", "getInstance"));
        getInstance.setAccessible(true);
        levelField = findField(mcClass, fld("net.minecraft.client.Minecraft", "level"));
        levelField.setAccessible(true);
        getBlockState = findMethodBySig(clientLevel, blockState, blockPosClass);  // (BlockPos)->BlockState
        getBlock      = findMethodBySig(blockState, block);                       // ()->Block
        getBlockState.setAccessible(true); getBlock.setAccessible(true);
        blockPosCtor = blockPosClass.getDeclaredConstructor(int.class, int.class, int.class);
        blockPosCtor.setAccessible(true);
        // reusable mutable BlockPos -> no per-block allocation during big scans
        Class<?> mutCls = fn("net.minecraft.core.BlockPos$MutableBlockPos");
        mutPos = mutCls.getDeclaredConstructor(int.class, int.class, int.class).newInstance(0, 0, 0);
        mutSet = mutCls.getMethod(mtd("net.minecraft.core.BlockPos$MutableBlockPos", "set"), int.class, int.class, int.class);
        mutSet.setAccessible(true);

        oreColor = new HashMap<>();
        for (String ore : ORE_FIELDS) {
            if (!wanted(ore)) continue;
            try {
                Field f = blocks.getDeclaredField(fld("net.minecraft.world.level.block.Blocks", ore));
                f.setAccessible(true);
                Object b = f.get(null);
                if (b != null) oreColor.put(b, colorFor(ore));
            } catch (Throwable ignore) { /* version may lack a given ore */ }
        }
    }

    public Object level() throws Exception {
        Object mc = getInstance.invoke(null);
        return mc == null ? null : levelField.get(mc);
    }

    public List<int[]> scanOres(int cx, int cy, int cz, int radius) throws Exception {
        return scanOres(cx, cy, cz, radius, radius);
    }

    /** Ore hits (int[]{x,y,z,0xRRGGBB}) in a box: +-rxz horizontally, +-ry vertically.
     *  A wide+thin slab covers your view cheaply (grows ~r^2, not r^3). */
    public List<int[]> scanOres(int cx, int cy, int cz, int rxz, int ry) throws Exception {
        List<int[]> hits = new ArrayList<>();
        Object lvl = level();
        if (lvl == null) return hits;
        for (int x = cx - rxz; x <= cx + rxz; x++)
            for (int y = cy - ry; y <= cy + ry; y++)
                for (int z = cz - rxz; z <= cz + rxz; z++) {
                    mutSet.invoke(mutPos, x, y, z);                 // reuse, no alloc
                    Object state = getBlockState.invoke(lvl, mutPos);
                    if (state == null) continue;
                    Object block = getBlock.invoke(state);
                    Integer col = oreColor.get(block);
                    if (col != null) hits.add(new int[]{x, y, z, col});
                }
        return hits;
    }

    public int oreTypeCount() { return oreColor.size(); }

    // Is the block at (x,y,z) air? (mining feedback: poll until the target turns to air).
    // Compares the Block singleton to Blocks.AIR -> robust, no isAir() declaring-class hunt.
    // Use a DEDICATED World instance off the scan thread (shared mutPos is not re-entrant).
    private Object airBlock; private boolean airResolved;
    public boolean isAir(int x, int y, int z) throws Exception {
        Object lvl = level(); if (lvl == null) return false;
        if (!airResolved) {
            airResolved = true;
            try {
                Field f = fn("net.minecraft.world.level.block.Blocks")
                        .getDeclaredField(fld("net.minecraft.world.level.block.Blocks", "AIR"));
                f.setAccessible(true); airBlock = f.get(null);
            } catch (Throwable ignore) {}
        }
        mutSet.invoke(mutPos, x, y, z);
        Object state = getBlockState.invoke(lvl, mutPos);
        if (state == null) return true;
        return airBlock != null && getBlock.invoke(state) == airBlock;
    }

    // Is the block at (x,y,z) WATER or LAVA? (source or flowing -- same Block singleton, state differs).
    // The miner uses this for Baritone-style avoidBreaking: never break a block touching a liquid
    // (would flood the tunnel / release lava). Resolve the singletons once, compare like isAir.
    private Object waterBlock, lavaBlock; private boolean liqResolved;
    public boolean isLiquid(int x, int y, int z) throws Exception {
        Object lvl = level(); if (lvl == null) return false;
        if (!liqResolved) {
            liqResolved = true;
            try {
                Field fw = fn("net.minecraft.world.level.block.Blocks")
                        .getDeclaredField(fld("net.minecraft.world.level.block.Blocks", "WATER"));
                fw.setAccessible(true); waterBlock = fw.get(null);
                Field fl = fn("net.minecraft.world.level.block.Blocks")
                        .getDeclaredField(fld("net.minecraft.world.level.block.Blocks", "LAVA"));
                fl.setAccessible(true); lavaBlock = fl.get(null);
            } catch (Throwable ignore) {}
        }
        mutSet.invoke(mutPos, x, y, z);
        Object state = getBlockState.invoke(lvl, mutPos);
        if (state == null) return false;
        Object b = getBlock.invoke(state);
        return (waterBlock != null && b == waterBlock) || (lavaBlock != null && b == lavaBlock);
    }

    // ---- chunk-storage scan: full vertical column, skips empty/non-ore sections ----
    private Method mGetChunk, mGetSections, mHasOnlyAir, mGetStates, mContainerGet, mMaybeHas, mMinSection;
    private boolean chunkResolved, chunkAvailable;
    private java.util.function.Predicate<Object> orePred;

    // ---- incremental per-chunk cache (like Wurst/Meteor search) ----
    // Scan each chunk ONCE when it enters range, cache its ore list keyed by chunk
    // coords, and reuse it thereafter. Only newly-entered chunks (as you move) and
    // the chunk you're standing in (for mining freshness) get scanned per pass, so
    // steady-state cost is tiny -- no more re-scanning the whole radius every time.
    private final Map<Long, List<int[]>> chunkCache = new HashMap<>();
    private List<int[]> cachedUnion = new ArrayList<>();
    private boolean lastChanged = true;
    // per-pass deltas so the caller updates ONLY changed chunks' GPU buffers
    private final List<Long> dirtyChunks = new ArrayList<>();   // (re)scanned this pass
    private final List<Long> goneChunks  = new ArrayList<>();   // evicted (left range)
    private static long ckey(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xffffffffL); }
    /** Whether the most recent scanAround() changed the ore set at all. */
    public boolean changedLastScan() { return lastChanged; }
    /** Chunk keys whose geometry needs (re)uploading; drains the list. */
    public List<Long> drainDirty() { List<Long> r = new ArrayList<>(dirtyChunks); dirtyChunks.clear(); return r; }
    /** Chunk keys whose buffer should be deleted (left range); drains the list. */
    public List<Long> drainGone()  { List<Long> r = new ArrayList<>(goneChunks);  goneChunks.clear();  return r; }
    /** The cached ore hits for one chunk (empty if none). */
    public List<int[]> chunkOres(long key) { List<int[]> l = chunkCache.get(key); return l == null ? java.util.Collections.emptyList() : l; }
    public List<Long> cachedKeys() { return new ArrayList<>(chunkCache.keySet()); }
    public static long chunkKey(int cx, int cz) { return ckey(cx, cz); }

    private void resolveChunk() {
        if (chunkResolved) return;
        chunkResolved = true;
        try {
            final String CHUNK_ACC = "net.minecraft.world.level.chunk.ChunkAccess";
            final String SECTION   = "net.minecraft.world.level.chunk.LevelChunkSection";
            final String CONTAINER = "net.minecraft.world.level.chunk.PalettedContainer";
            Class<?> level     = fn("net.minecraft.world.level.Level");
            Class<?> chunkAcc  = fn(CHUNK_ACC);
            Class<?> section   = fn(SECTION);
            Class<?> container = fn(CONTAINER);
            // overloaded -> resolve by signature (obf names ambiguous across overloads)
            mGetChunk    = byParams(level, chunkAcc, int.class, int.class);            // getChunk(int,int)
            mContainerGet= byParams(container, null, int.class, int.class, int.class); // get(int,int,int)
            if (mGetChunk == null || mContainerGet == null) throw new NoSuchMethodException("getChunk/get by signature");
            // unique names -> deobf->obf via the Mojang map (identity on Lunar)
            mGetSections = chunkAcc.getMethod(mtd(CHUNK_ACC, "getSections"));
            mHasOnlyAir  = section.getMethod(mtd(SECTION, "hasOnlyAir"));
            mGetStates   = section.getMethod(mtd(SECTION, "getStates"));
            // getMinSectionY is declared on LevelHeightAccessor (ChunkAccess extends it),
            // so the obf name lives under THAT class in the map, not ChunkAccess.
            final String LHA = "net.minecraft.world.level.LevelHeightAccessor";
            mMinSection  = methodTry(chunkAcc, mtd(LHA, "getMinSectionY"), mtd(LHA, "getMinSection"),
                                               mtd(CHUNK_ACC, "getMinSectionY"), mtd(CHUNK_ACC, "getMinSection"));   // section Y = (minSection+i)*16
            mMaybeHas    = container.getMethod(mtd(CONTAINER, "maybeHas"), java.util.function.Predicate.class);
            orePred = (s) -> { try { return oreColor.containsKey(getBlock.invoke(s)); } catch (Throwable t) { return false; } };
            chunkAvailable = true;
        } catch (Throwable t) {
            chunkAvailable = false;
            Client.log("prism: chunk scan unavailable, will use cube -> " + t);
        }
    }

    private static Method methodTry(Class<?> c, String... names) throws NoSuchMethodException {
        for (String n : names) { try { return c.getMethod(n); } catch (NoSuchMethodException ignore) {} }
        throw new NoSuchMethodException(c.getName() + " none of " + java.util.Arrays.toString(names));
    }

    /** Scan ores across a (2R+1)^2 chunk area, full vertical column. Skips air and
     *  non-ore sections via the palette pre-check, so deep ores show from anywhere. */
    public List<int[]> scanOresChunked(int cx, int cy, int cz, int chunkR) throws Exception {
        resolveChunk();
        if (!chunkAvailable) throw new IllegalStateException("chunk scan unavailable");
        List<int[]> hits = new ArrayList<>();
        Object lvl = level();
        if (lvl == null) return hits;
        long t0 = System.nanoTime();
        int pcx = cx >> 4, pcz = cz >> 4;
        int sectionsScanned = 0, oreSections = 0;
        for (int dz = -chunkR; dz <= chunkR; dz++)
            for (int dx = -chunkR; dx <= chunkR; dx++) {
                Object chunk = mGetChunk.invoke(lvl, pcx + dx, pcz + dz);
                if (chunk == null) continue;
                Object[] sections = (Object[]) mGetSections.invoke(chunk);
                int minSection = (Integer) mMinSection.invoke(chunk);
                int baseX = (pcx + dx) << 4, baseZ = (pcz + dz) << 4;
                for (int si = 0; si < sections.length; si++) {
                    Object sec = sections[si];
                    if (sec == null || (Boolean) mHasOnlyAir.invoke(sec)) continue;
                    Object states = mGetStates.invoke(sec);
                    sectionsScanned++;
                    if (!(Boolean) mMaybeHas.invoke(states, orePred)) continue;   // no ore in palette -> skip
                    oreSections++;
                    int by = (minSection + si) * 16;
                    for (int y = 0; y < 16; y++)
                        for (int x = 0; x < 16; x++)
                            for (int z = 0; z < 16; z++) {
                                Object st = mContainerGet.invoke(states, x, y, z);
                                Integer col = oreColor.get(getBlock.invoke(st));
                                if (col != null) hits.add(new int[]{ baseX + x, by + y, baseZ + z, col });
                            }
                }
            }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        Client.log("prism scan: chunks=" + ((2*chunkR+1)*(2*chunkR+1)) + " sectionsScanned=" + sectionsScanned
                + " oreSections=" + oreSections + " ores=" + hits.size() + " in " + ms + "ms");
        return hits;
    }

    /** Scan a SINGLE chunk's full column. Returns its ore hits (possibly empty), or
     *  null if the chunk isn't loaded (so the caller doesn't cache it and retries). */
    private List<int[]> scanChunk(Object lvl, int pcx, int pcz) {
        try {
            Object chunk = mGetChunk.invoke(lvl, pcx, pcz);
            if (chunk == null) return null;                   // not loaded yet
            Object[] sections = (Object[]) mGetSections.invoke(chunk);
            int minSection = (Integer) mMinSection.invoke(chunk);
            int baseX = pcx << 4, baseZ = pcz << 4;
            List<int[]> hits = new ArrayList<>();
            boolean anyReal = false;                          // any non-air section = real terrain
            for (int si = 0; si < sections.length; si++) {
                Object sec = sections[si];
                if (sec == null || (Boolean) mHasOnlyAir.invoke(sec)) continue;
                anyReal = true;
                Object states = mGetStates.invoke(sec);
                if (!(Boolean) mMaybeHas.invoke(states, orePred)) continue;   // no ore in palette -> skip
                int by = (minSection + si) * 16;
                for (int y = 0; y < 16; y++)
                    for (int x = 0; x < 16; x++)
                        for (int z = 0; z < 16; z++) {
                            Object st = mContainerGet.invoke(states, x, y, z);
                            Integer col = oreColor.get(getBlock.invoke(st));
                            if (col != null) hits.add(new int[]{ baseX + x, by + y, baseZ + z, col });
                        }
            }
            // A chunk with NO non-air sections is the client's all-air placeholder
            // (EmptyLevelChunk) for data still streaming in -> return null so we DON'T
            // cache it and retry next pass; real terrain always has solid sections.
            if (!anyReal) return null;
            return hits;
        } catch (Throwable t) { return null; }                // treat any read failure as "not ready"
    }

    /** Incremental scan of the (2R+1)^2 chunk area around the player. Only scans chunks
     *  not already cached (plus the player's current chunk each pass, for mining), evicts
     *  chunks that fell out of range, and returns the cached union. changedLastScan()
     *  reports whether the set actually changed this pass. */
    public List<int[]> scanAround(int px, int pz, int chunkR) throws Exception {
        resolveChunk();
        if (!chunkAvailable) throw new IllegalStateException("chunk scan unavailable");
        Object lvl = level();
        if (lvl == null) { lastChanged = false; return cachedUnion; }
        long t0 = System.nanoTime();
        int pcx = px >> 4, pcz = pz >> 4;
        boolean changed = false;

        java.util.Set<Long> inRange = new java.util.HashSet<>();
        for (int dz = -chunkR; dz <= chunkR; dz++)
            for (int dx = -chunkR; dx <= chunkR; dx++) inRange.add(ckey(pcx + dx, pcz + dz));
        java.util.Iterator<Long> it = chunkCache.keySet().iterator();        // evict out-of-range
        while (it.hasNext()) { long k = it.next(); if (!inRange.contains(k)) { it.remove(); goneChunks.add(k); changed = true; } }

        long ck = ckey(pcx, pcz);                                            // refresh local chunk (mining)
        List<int[]> curOld = chunkCache.get(ck);
        List<int[]> curNew = scanChunk(lvl, pcx, pcz);
        if (curNew != null) {
            if (curOld == null || curOld.size() != curNew.size()) { changed = true; dirtyChunks.add(ck); }
            chunkCache.put(ck, curNew);
        }

        int scanned = 0;                                                     // scan newly-entered chunks
        for (int dz = -chunkR; dz <= chunkR; dz++)
            for (int dx = -chunkR; dx <= chunkR; dx++) {
                long k = ckey(pcx + dx, pcz + dz);
                if (chunkCache.containsKey(k)) continue;
                List<int[]> cl = scanChunk(lvl, pcx + dx, pcz + dz);
                if (cl != null) { chunkCache.put(k, cl); dirtyChunks.add(k); changed = true; scanned++; }
            }

        if (changed) {
            cachedUnion = new ArrayList<>();
            for (List<int[]> l : chunkCache.values()) cachedUnion.addAll(l);
            if (scanned > 0)
                Client.log("prism scan(incr): +" + scanned + " new chunks, cached=" + chunkCache.size()
                        + " ores=" + cachedUnion.size() + " in " + ((System.nanoTime() - t0) / 1_000_000) + "ms");
        }
        lastChanged = changed;
        return cachedUnion;
    }

    static Field findField(Class<?> c, String n) throws NoSuchFieldException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try { return k.getDeclaredField(n); } catch (NoSuchFieldException ignore) {}
        }
        throw new NoSuchFieldException(n);
    }
    // first method (declared up the hierarchy, then public/interface) whose params
    // match exactly and whose return type is assignable to retAssignable (null = any).
    // Robust to obfuscation for overloaded names like getChunk(int,int)/get(int,int,int).
    static Method byParams(Class<?> c, Class<?> retAssignable, Class<?>... params) {
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            for (Method mm : k.getDeclaredMethods())
                if (java.util.Arrays.equals(mm.getParameterTypes(), params)
                        && (retAssignable == null || retAssignable.isAssignableFrom(mm.getReturnType())))
                    return mm;
        for (Method mm : c.getMethods())
            if (java.util.Arrays.equals(mm.getParameterTypes(), params)
                    && (retAssignable == null || retAssignable.isAssignableFrom(mm.getReturnType())))
                return mm;
        return null;
    }

    static Method findMethodBySig(Class<?> c, Class<?> ret, Class<?>... params) {
        for (Method mm : c.getMethods())
            if (mm.getReturnType() == ret && java.util.Arrays.equals(mm.getParameterTypes(), params)) return mm;
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            for (Method mm : k.getDeclaredMethods())
                if (mm.getReturnType() == ret && java.util.Arrays.equals(mm.getParameterTypes(), params)) return mm;
        throw new RuntimeException("no method " + ret.getSimpleName() + "(" + params.length + " args) on " + c.getName());
    }
}
