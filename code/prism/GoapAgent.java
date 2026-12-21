package prism;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// Wires GOAP to our primitives: defines the Minecraft mining tech tree as actions, executes the
// real mining via AutoMiner, stubs steps we can't do in-game yet (chop wood / craft -> instant,
// planning-only), and runs a plan->execute->replan loop toward a goal. The point: the bot DERIVES
// the dependency chain (need iron pickaxe -> need iron -> need stone pickaxe -> ...) itself.
public class GoapAgent {
    private final AutoMiner mine;
    private final GameAccess ga;
    private final int scanR;
    private volatile boolean running = true;

    public GoapAgent(Humanizer hz, Mappings m, ClassLoader loader, int scanR) throws Exception {
        this.mine = new AutoMiner(hz, m, loader);
        this.ga = new GameAccess(m, loader);
        this.scanR = scanR;
    }
    public void stop() { running = false; mine.stop(); }

    // real mining executor for one ore type (creative: tool tier doesn't gate breaking, but the
    // tech-tree preconditions still drive the PLAN so it reasons like real Minecraft)
    private boolean mineOre(String ore) {
        int budget = (ore.equals("diamond") || ore.equals("gold") || ore.equals("redstone")) ? 120 : 45;
        return mine.mineOne(new String[]{ ore }, scanR, budget) == 1;
    }

    private List<Goap.Action> buildActions() {
        List<Goap.Action> a = new ArrayList<>();
        // --- tool tech tree (stubbed: not wired to in-game crafting yet) ---
        a.add(Goap.action("get_wood",            Goap.m(),                                  Goap.m("wood",1),               1, null));
        a.add(Goap.action("craft_wood_pickaxe",  Goap.m("wood",3),                          Goap.m("has_wood_pick",1),      1, null));
        a.add(Goap.action("mine_stone",          Goap.m("has_wood_pick",1),                 Goap.m("stone",1),              1, null));
        a.add(Goap.action("craft_stone_pickaxe", Goap.m("stone",3,"has_wood_pick",1),       Goap.m("has_stone_pick",1),     1, null));
        a.add(Goap.action("craft_iron_pickaxe",  Goap.m("iron",3,"has_stone_pick",1),       Goap.m("has_iron_pick",1),      1, null));
        // --- real ore mining (gated by tool tier, like real Minecraft) ---
        a.add(Goap.action("mine_coal",     Goap.m("has_wood_pick",1),  Goap.m("coal",1),     3, () -> mineOre("coal")));
        a.add(Goap.action("mine_copper",   Goap.m("has_wood_pick",1),  Goap.m("copper",1),   3, () -> mineOre("copper")));
        a.add(Goap.action("mine_lapis",    Goap.m("has_stone_pick",1), Goap.m("lapis",1),    3, () -> mineOre("lapis")));
        a.add(Goap.action("mine_iron",     Goap.m("has_stone_pick",1), Goap.m("iron",1),     3, () -> mineOre("iron")));
        a.add(Goap.action("mine_redstone", Goap.m("has_iron_pick",1),  Goap.m("redstone",1), 5, () -> mineOre("redstone")));
        a.add(Goap.action("mine_gold",     Goap.m("has_iron_pick",1),  Goap.m("gold",1),     5, () -> mineOre("gold")));
        a.add(Goap.action("mine_diamond",  Goap.m("has_iron_pick",1),  Goap.m("diamond",1),  5, () -> mineOre("diamond")));
        return a;
    }

    private static Map<String,Integer> parseGoal(String s) {
        Map<String,Integer> g = new HashMap<>();
        for (String tok : s.split("\\s*,\\s*")) {
            String[] kv = tok.split(":");
            if (kv.length == 2) try { g.put(kv[0].trim(), Integer.parseInt(kv[1].trim())); } catch (Exception ignore) {}
        }
        return g;
    }

    /** Plan toward goalStr (e.g. "iron:2,coal:1"), execute, replan on failure. */
    public void run(String goalStr) {
        Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < 200; i++) { try { ga.localPlayer(); break; } catch (Throwable e) { Thread.sleep(100); } }
                Map<String,Integer> goal = parseGoal(goalStr);
                Client.log("=== GOAP: goal " + goal + " ===");

                // (1) PLANNING DEMO: show it derives the full diamond tech tree (no execution)
                List<Goap.Action> demo = Goap.plan(new HashMap<>(), Goap.m("diamond",1), buildActions(), 300000);
                Client.log("GOAP plan for diamond>=1 (derived tech tree): " + names(demo));

                // (2) EXECUTE toward the real goal, replanning around failed actions
                List<Goap.Action> avail = buildActions();
                Map<String,Integer> state = new HashMap<>();
                int replans = 0;
                while (running && !met(state, goal) && replans < 40) {
                    List<Goap.Action> plan = Goap.plan(state, goal, avail, 300000);
                    if (plan == null) { Client.log("GOAP: no plan to reach goal (missing/blocked actions) -> stop"); break; }
                    Client.log("GOAP plan (" + plan.size() + "): " + names(plan));
                    boolean replan = false;
                    for (Goap.Action a : plan) {
                        if (!running) break;
                        if (a.stub()) { Client.log("  [stub] " + a.name); applyEff(state, a); }
                        else {
                            Client.log("  [do]   " + a.name + " ...");
                            long t0 = System.currentTimeMillis();
                            boolean ok = a.exec.getAsBoolean();
                            double s = (System.currentTimeMillis() - t0) / 1000.0;
                            if (ok) { applyEff(state, a); Client.log(String.format("  [ok]   %s (%.1fs) -> %s", a.name, s, state)); }
                            else { Client.log("  [fail] " + a.name + " -> drop it, replan"); avail.removeIf(x -> x.name.equals(a.name)); replan = true; }
                        }
                        if (replan || met(state, goal)) break;
                    }
                    if (replan) replans++;
                }
                Client.log("=== GOAP DONE: goal " + (met(state, goal) ? "ACHIEVED" : "NOT achieved") + " | state=" + state + " ===");
            } catch (Throwable e) { Client.log("GOAP threw: " + e); }
        }, "prism-goap");
        t.setDaemon(true); t.start();
    }

    private static boolean met(Map<String,Integer> s, Map<String,Integer> goal) {
        for (Map.Entry<String,Integer> e : goal.entrySet()) if (s.getOrDefault(e.getKey(),0) < e.getValue()) return false;
        return true;
    }
    private static void applyEff(Map<String,Integer> s, Goap.Action a) {
        for (Map.Entry<String,Integer> e : a.eff.entrySet()) s.merge(e.getKey(), e.getValue(), Integer::sum);
    }
    private static String names(List<Goap.Action> p) {
        if (p == null) return "(no plan)";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < p.size(); i++) { if (i>0) b.append(" -> "); b.append(p.get(i).name); }
        return b.toString();
    }
}
