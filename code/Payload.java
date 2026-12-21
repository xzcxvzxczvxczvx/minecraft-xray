// prism bootstrap (Phase 1a+). Loaded into the target JVM by the native DLL via
// DefineClass. Its only job: stand up a classloader over the prism payload dir
// and hand off to the real client framework (prism.Client). Keeping this class
// dependency-free is what lets DefineClass load it raw; everything else lives in
// the payload dir and is loaded normally (so the client can be many classes and
// updated without re-injecting native code).
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

public class Payload {
    static final String PAYLOAD_DIR = "C:\\Users\\user\\prism\\payload";
    static final String ASM_JAR = "C:\\Users\\user\\prism\\asm-9.7.jar";  // for bytecode render-hook

    public static int run() {
        try {
            URL[] cp = { new File(PAYLOAD_DIR).toURI().toURL(), new File(ASM_JAR).toURI().toURL() };
            // parent = the loader that loaded the game/Target, so the framework
            // can see the host's classes (Minecraft / Target) by delegation.
            ClassLoader parent = ClassLoader.getSystemClassLoader();
            URLClassLoader loader = new URLClassLoader(cp, parent);
            Class<?> client = Class.forName("prism.Client", true, loader);
            Object inst = client.getDeclaredConstructor().newInstance();
            client.getMethod("start").invoke(inst);
            log("bootstrap: loaded + started prism.Client OK");
            return 1337;   // sentinel the native side checks
        } catch (Throwable t) {
            log("bootstrap FAILED: " + t);
            return -1;
        }
    }

    static void log(String s) {
        try {
            Files.writeString(Path.of("C:\\Users\\user\\prism\\prism_payload.txt"), s + System.lineSeparator(),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignore) {}
    }
}
