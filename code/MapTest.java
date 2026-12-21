// Headless unit test for prism.MojangMappings: parse a sample of Mojang's
// ProGuard mapping format and assert deobf -> obf lookups for the exact path
// prism needs (Minecraft client class, its player field, Entity position fields).
import prism.MojangMappings;

public class MapTest {
    static int fails = 0;
    static void check(String what, String got, String want) {
        boolean ok = want.equals(got);
        if (!ok) fails++;
        System.out.println((ok ? "  ok  " : " FAIL ") + what + " = " + got + (ok ? "" : "  (want " + want + ")"));
    }

    public static void main(String[] a) {
        // a trimmed slice in Mojang client.txt format
        String sample = String.join("\n",
            "# comment line",
            "net.minecraft.client.Minecraft -> fmn:",
            "    net.minecraft.client.player.LocalPlayer player -> s",
            "    int x -> f",
            "    net.minecraft.client.player.LocalPlayer getInstance() -> R",
            "net.minecraft.world.entity.Entity -> bsp:",
            "    double xo -> p",
            "    double yo -> q",
            "    double zo -> r",
            "    23:24:void tick() -> l");

        MojangMappings m = MojangMappings.parse(sample);
        System.out.println("parsed classes: " + m.classCount());

        check("class Minecraft", m.obfClass("net.minecraft.client.Minecraft"), "fmn");
        check("class Entity",    m.obfClass("net.minecraft.world.entity.Entity"), "bsp");
        check("Minecraft.player", m.obfField("net.minecraft.client.Minecraft", "player"), "s");
        check("Entity.xo", m.obfField("net.minecraft.world.entity.Entity", "xo"), "p");
        check("Entity.yo", m.obfField("net.minecraft.world.entity.Entity", "yo"), "q");
        check("Entity.zo", m.obfField("net.minecraft.world.entity.Entity", "zo"), "r");
        // methods are skipped (fields-only) -> tick must NOT be a field
        check("Entity.tick not a field", m.obfField("net.minecraft.world.entity.Entity", "tick"), "tick");
        // unmapped passthrough
        check("unmapped passthrough", m.obfClass("does.not.Exist"), "does.not.Exist");

        System.out.println(fails == 0 ? "MAPTEST PASS" : ("MAPTEST FAIL (" + fails + ")"));
        System.exit(fails == 0 ? 0 : 1);
    }
}
