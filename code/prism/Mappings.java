package prism;

import java.util.HashMap;
import java.util.Map;

// Platform-agnostic mapping profile: logical accessors -> concrete JVM names,
// keyed by {client, mcVersion}. Vanilla profiles are filled from Mojang/Yarn
// mappings; Lunar profiles from live class enumeration. The "test" profile
// targets the throwaway Target so the resolver is unit-testable with no game.
//
// Start minimal (just the player position) and grow fields as phases land
// (world/chunkProvider/blockState for X-ray, etc.).
public class Mappings {
    public String name;

    // --- the test (static) path: x/y/z are static fields on one class ---
    public String posOwnerClass;   // class holding static x/y/z (test only)
    public boolean staticPos;      // true = static fields (the test target)
    public String fx, fy, fz;      // field names for x, y, z

    // --- the real-client (instance) path ---
    // Minecraft.getInstance().player -> (Entity).position (Vec3) -> Vec3.x/y/z
    public boolean useMojang;      // resolve names below deobf->obf via MojangMappings
    public String mappingFile;     // path to that version's client.txt (when useMojang)
    public String mcClass;         // net.minecraft.client.Minecraft
    public String getInstanceName; // getInstance
    public String playerField;     // player
    public String entityClass;     // net.minecraft.world.entity.Entity (declares position)
    public String posField;        // position (a Vec3)
    public String vecClass;        // net.minecraft.world.phys.Vec3 (holds x/y/z)
    public String fyaw = "yRot";   // Entity yaw field (deobf Mojang name)
    public String fpitch = "xRot"; // Entity pitch field

    private static final Map<String, Mappings> REG = new HashMap<>();

    static {
        // headless test profile -> reads Target.x/y/z (static doubles)
        Mappings t = new Mappings();
        t.name = "test"; t.posOwnerClass = "Target"; t.staticPos = true;
        t.fx = "x"; t.fy = "y"; t.fz = "z";
        reg(t);

        // vanilla 1.21: deobf names (stable) resolved to obf at runtime via Mojang map.
        Mappings v21 = new Mappings();
        v21.name = "vanilla-1.21";
        v21.useMojang = true;
        v21.mappingFile = "C:\\Users\\user\\prism\\client_1_21.txt"; // TODO: runtime download
        v21.mcClass = "net.minecraft.client.Minecraft";
        v21.getInstanceName = "getInstance";
        v21.playerField = "player";
        v21.entityClass = "net.minecraft.world.entity.Entity";
        v21.posField = "position";
        v21.vecClass = "net.minecraft.world.phys.Vec3";
        v21.fx = "x"; v21.fy = "y"; v21.fz = "z";
        reg(v21);

        // Lunar 1.21: Lunar's Genesis loader exposes DEOBFUSCATED Mojang names
        // directly (verified by recon), so useMojang=false -- names used as-is.
        Mappings lun = new Mappings();
        lun.name = "lunar-1.21";
        lun.useMojang = false;
        lun.mcClass = "net.minecraft.client.Minecraft";
        lun.getInstanceName = "getInstance";
        lun.playerField = "player";
        lun.entityClass = "net.minecraft.world.entity.Entity";
        lun.posField = "position";
        lun.vecClass = "net.minecraft.world.phys.Vec3";
        lun.fx = "x"; lun.fy = "y"; lun.fz = "z";
        reg(lun);

        // --- other real profiles: stubbed; fill later ---
        reg(stub("vanilla-1.8.9"));
        reg(stub("vanilla-1.7.10"));
        reg(stub("lunar-1.8.9"));
        reg(stub("lunar-1.7.10"));
    }

    private static Mappings stub(String n) { Mappings m = new Mappings(); m.name = n; return m; }
    private static void reg(Mappings m) { REG.put(m.name, m); }

    public static Mappings get(String key) { return REG.get(key); }
    public boolean isFilled() { return staticPos ? posOwnerClass != null : mcClass != null; }
}
