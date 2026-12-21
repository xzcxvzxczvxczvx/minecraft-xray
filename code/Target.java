// Throwaway JVM target for headless prism testing. Stands in for "the game":
// holds a live, mutating X/Y/Z so the injected DLL can practice reading entity
// state over JNI without ever touching Minecraft. Run with java.exe (console),
// NOT javaw, so it can't be confused with the real client.
public class Target {
    public static volatile double x = 100.5, y = 64.0, z = -42.25;
    public static volatile long ticks = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("Target up pid=" + ProcessHandle.current().pid());
        System.out.flush();
        while (true) {           // keep the JVM alive + state moving
            ticks++;
            x += 0.1;
            Thread.sleep(100);
        }
    }
}
