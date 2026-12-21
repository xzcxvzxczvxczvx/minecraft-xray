// Headless structural validation of the vanilla read path against the REAL
// obfuscated client.jar (no rendering, no running game). Resolves the deobf
// path via Mojang mappings, verifies each obf class/field exists with the right
// type in the actual bytecode, and constructs a real Vec3 to prove the field
// read works. If this passes, GameAccess will read a live player once one exists.
import prism.MojangMappings;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class JarProbe {
    public static void main(String[] a) throws Exception {
        String mapFile = a[0], clientJar = a[1], libsDir = a[2];
        MojangMappings m = MojangMappings.parseFile(mapFile);

        List<URL> cp = new ArrayList<>();
        cp.add(new File(clientJar).toURI().toURL());
        Files.walk(Path.of(libsDir)).filter(p -> p.toString().endsWith(".jar"))
             .forEach(p -> { try { cp.add(p.toUri().toURL()); } catch (Exception e) {} });
        URLClassLoader cl = new URLClassLoader(cp.toArray(new URL[0]), ClassLoader.getSystemClassLoader());
        System.out.println("classpath jars: " + cp.size());

        String mcO     = m.obfClass("net.minecraft.client.Minecraft");
        String playerO = m.obfField("net.minecraft.client.Minecraft", "player");
        String lpO     = m.obfClass("net.minecraft.client.player.LocalPlayer");
        String entO    = m.obfClass("net.minecraft.world.entity.Entity");
        String posO    = m.obfField("net.minecraft.world.entity.Entity", "position");
        String vecO    = m.obfClass("net.minecraft.world.phys.Vec3");
        String xO      = m.obfField("net.minecraft.world.phys.Vec3", "x");
        String yO      = m.obfField("net.minecraft.world.phys.Vec3", "y");
        String zO      = m.obfField("net.minecraft.world.phys.Vec3", "z");
        System.out.println("obf  Minecraft=" + mcO + " player=" + playerO + " LocalPlayer=" + lpO
                + " Entity=" + entO + " position=" + posO + " Vec3=" + vecO + " x/y/z=" + xO + "/" + yO + "/" + zO);

        Class<?> mc = Class.forName(mcO, false, cl);
        Field pf = findField(mc, playerO);
        System.out.println("Minecraft." + playerO + " : " + pf.getType().getName());

        Class<?> ent = Class.forName(entO, false, cl);
        Field posf = findField(ent, posO);
        System.out.println("Entity." + posO + " : " + posf.getType().getName());

        Class<?> vec = Class.forName(vecO, false, cl);
        Field xf = findField(vec, xO), yf = findField(vec, yO), zf = findField(vec, zO);
        System.out.println("Vec3 " + xO + "/" + yO + "/" + zO + " types: "
                + xf.getType() + "," + yf.getType() + "," + zf.getType());

        // construct a real Vec3 and read it back through the resolved fields
        Constructor<?> ctor = vec.getDeclaredConstructor(double.class, double.class, double.class);
        ctor.setAccessible(true);
        Object v = ctor.newInstance(1.5, 2.5, 3.5);
        xf.setAccessible(true); yf.setAccessible(true); zf.setAccessible(true);
        double rx = xf.getDouble(v), ry = yf.getDouble(v), rz = zf.getDouble(v);
        System.out.println("read Vec3(1.5,2.5,3.5) -> " + rx + "," + ry + "," + rz);

        boolean posOk =
              pf.getType().getName().equals(lpO)             // Minecraft.player is LocalPlayer
           && posf.getType().getName().equals(vecO)          // Entity.position is Vec3
           && xf.getType() == double.class                   // Vec3.x is double
           && rx == 1.5 && ry == 2.5 && rz == 3.5;            // field read works

        // --- X-ray path (1b): Minecraft.level -> getBlockState(BlockPos) -> getBlock() vs Blocks.* ---
        String clientLevelO = m.obfClass("net.minecraft.client.multiplayer.ClientLevel");
        String levelFieldO  = m.obfField("net.minecraft.client.Minecraft", "level");
        String blockStateO  = m.obfClass("net.minecraft.world.level.block.state.BlockState");
        String blockO       = m.obfClass("net.minecraft.world.level.block.Block");
        String blockPosO    = m.obfClass("net.minecraft.core.BlockPos");
        String blocksO      = m.obfClass("net.minecraft.world.level.block.Blocks");
        String diamondO     = m.obfField("net.minecraft.world.level.block.Blocks", "DIAMOND_ORE");
        System.out.println("obf  ClientLevel=" + clientLevelO + " level=" + levelFieldO + " BlockState=" + blockStateO
                + " Block=" + blockO + " BlockPos=" + blockPosO + " Blocks=" + blocksO + " DIAMOND_ORE=" + diamondO);

        Class<?> clientLevel = Class.forName(clientLevelO, false, cl);
        Class<?> blockState  = Class.forName(blockStateO, false, cl);
        Class<?> block       = Class.forName(blockO, false, cl);
        Class<?> blockPos    = Class.forName(blockPosO, false, cl);
        Class<?> blocks      = Class.forName(blocksO, false, cl);

        Field lf = findField(mc, levelFieldO);
        boolean levelOk = lf.getType().getName().equals(clientLevelO);
        java.lang.reflect.Method getBlockState = findMethodBySig(clientLevel, blockState, blockPos);
        java.lang.reflect.Method getBlock      = findMethodBySig(blockState, block);
        Constructor<?> bpCtor = blockPos.getDeclaredConstructor(int.class, int.class, int.class);
        Field diamond = findField(blocks, diamondO);
        boolean diamondOk = block.isAssignableFrom(diamond.getType());
        System.out.println("X-ray  Minecraft.level==ClientLevel:" + levelOk
                + "  getBlockState(BlockPos)->BlockState:" + (getBlockState != null)
                + "  BlockState.getBlock()->Block:" + (getBlock != null)
                + "  BlockPos(int,int,int):" + (bpCtor != null)
                + "  Blocks.DIAMOND_ORE:Block:" + diamondOk);
        boolean xrayOk = levelOk && getBlockState != null && getBlock != null && bpCtor != null && diamondOk;

        boolean ok = posOk && xrayOk;
        System.out.println(ok ? "JARPROBE PASS" : "JARPROBE FAIL (pos=" + posOk + " xray=" + xrayOk + ")");
        System.exit(ok ? 0 : 1);
    }

    static Field findField(Class<?> c, String n) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try { return k.getDeclaredField(n); } catch (NoSuchFieldException ignore) {}
        }
        throw new RuntimeException("field not found: " + n + " in " + c.getName());
    }

    // find a method by signature (return + params), robust to obfuscated names.
    static java.lang.reflect.Method findMethodBySig(Class<?> c, Class<?> ret, Class<?>... params) {
        for (java.lang.reflect.Method mm : c.getMethods()) {                  // public, incl. inherited/interfaces
            if (mm.getReturnType() == ret && java.util.Arrays.equals(mm.getParameterTypes(), params)) return mm;
        }
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {              // declared, incl. non-public, up hierarchy
            for (java.lang.reflect.Method mm : k.getDeclaredMethods()) {
                if (mm.getReturnType() == ret && java.util.Arrays.equals(mm.getParameterTypes(), params)) return mm;
            }
        }
        return null;
    }
}
