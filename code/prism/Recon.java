package prism;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

// Lunar (and any non-vanilla client) recon: from inside the live JVM, dump the
// threads + their classloaders and the render/client thread's live stack trace
// (whose class names ARE the game's real runtime class names, obfuscated or not),
// then probe candidate Minecraft class names in each loader. Output feeds the
// per-client mapping profile.
public class Recon {
    public static void run() {
        Client.log("=== prism recon ===");
        Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        Set<ClassLoader> loaders = new LinkedHashSet<>();

        for (Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
            Thread t = e.getKey();
            ClassLoader cl = t.getContextClassLoader();
            if (cl != null) loaders.add(cl);
            String n = t.getName();
            // dump the stack of the threads that run the game (reveals real class names)
            if (n.contains("Render") || n.contains("Client") || n.equals("main") || n.contains("Game")) {
                Client.log("thread '" + n + "' loader=" + id(cl) + " depth=" + e.getValue().length);
                StackTraceElement[] st = e.getValue();
                for (int i = 0; i < Math.min(st.length, 18); i++)
                    Client.log("   @ " + st[i].getClassName() + "." + st[i].getMethodName());
            }
        }
        Client.log("distinct context loaders: " + loaders.size());
        for (ClassLoader cl : loaders) Client.log("  loader " + id(cl) + " parent=" + id(cl.getParent()));

        // probe candidate Minecraft class names (vanilla obf 1.21.x, Yarn, Mojmap) in each loader + system
        String[] cands = {
            "net.minecraft.client.Minecraft", "net.minecraft.client.MinecraftClient",
            "gfj", "fmn", "epw", "eik",                       // various-version vanilla obf guesses
            "net.minecraft.class_310"                          // intermediary (Fabric) Minecraft
        };
        Set<ClassLoader> probe = new LinkedHashSet<>(loaders);
        probe.add(ClassLoader.getSystemClassLoader());
        for (ClassLoader cl : probe)
            for (String c : cands) {
                try { Class.forName(c, false, cl); Client.log("FOUND class '" + c + "' in " + id(cl)); }
                catch (Throwable ignore) {}
            }
        Client.log("=== recon end ===");
    }

    static String id(ClassLoader cl) {
        return cl == null ? "null"
            : cl.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(cl));
    }
}
