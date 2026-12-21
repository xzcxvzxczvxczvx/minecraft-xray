package prism;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

// Phase 4 (low-compute brain) -- GOAP: Goal-Oriented Action Planning (the F.E.A.R. technique).
// Given a GOAL (e.g. diamond>=1) and a set of ACTIONS with preconditions/effects, it searches
// (A* over world-STATES, not map positions) for the cheapest action chain that reaches the goal,
// then executes it on our primitives, replanning when an action fails. ~Zero compute, no model.
// State = Map<var,count> (booleans as 0/1). This is the "decides how to play" layer: it derives
// the Minecraft tech tree (wood->stone->iron->diamond pickaxe) itself instead of a fixed script.
public class Goap {

    // An action: preconditions (var -> min required), effects (var -> delta), cost, optional
    // real executor (null = stub: a step we can't do in-game yet, e.g. crafting -> instant success).
    public static class Action {
        final String name;
        final Map<String,Integer> pre, eff;
        final double cost;
        final java.util.function.BooleanSupplier exec;   // null = stub
        Action(String name, Map<String,Integer> pre, Map<String,Integer> eff, double cost, java.util.function.BooleanSupplier exec) {
            this.name = name; this.pre = pre; this.eff = eff; this.cost = cost; this.exec = exec;
        }
        boolean stub() { return exec == null; }
    }

    public static Action action(String name, Map<String,Integer> pre, Map<String,Integer> eff, double cost, java.util.function.BooleanSupplier exec) {
        return new Action(name, pre, eff, cost, exec);
    }
    public static Map<String,Integer> m(Object... kv) {
        Map<String,Integer> r = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) r.put((String)kv[i], (Integer)kv[i+1]);
        return r;
    }

    // ---- the planner: A* over states ----
    public static List<Action> plan(Map<String,Integer> start, Map<String,Integer> goal, List<Action> actions, int maxNodes) {
        Map<String,Integer> cap = caps(goal, actions);     // bound each var so the state space is finite
        String s0 = key(clamp(start, cap));
        Map<String,Map<String,Integer>> states = new HashMap<>(); states.put(s0, clamp(start, cap));
        Map<String,Double> g = new HashMap<>(); g.put(s0, 0.0);
        Map<String,String> cameKey = new HashMap<>(); Map<String,Action> cameAct = new HashMap<>();
        PriorityQueue<double[]> open = new PriorityQueue<>((a,b) -> Double.compare(a[1], b[1]));
        // open holds [index,f]; we map index->stateKey to avoid boxing state in the queue
        List<String> idx = new ArrayList<>(); idx.add(s0);
        open.add(new double[]{0, h(states.get(s0), goal)});
        int expanded = 0;
        while (!open.isEmpty() && expanded < maxNodes) {
            String ck = idx.get((int) open.poll()[0]);
            Map<String,Integer> cs = states.get(ck);
            if (met(cs, goal)) return reconstruct(cameKey, cameAct, ck);
            expanded++;
            double cg = g.getOrDefault(ck, Double.MAX_VALUE);
            for (Action a : actions) {
                if (!applicable(a, cs)) continue;
                Map<String,Integer> ns = clamp(apply(cs, a), cap);
                String nk = key(ns);
                double tentative = cg + a.cost;
                if (tentative < g.getOrDefault(nk, Double.MAX_VALUE)) {
                    states.put(nk, ns); g.put(nk, tentative); cameKey.put(nk, ck); cameAct.put(nk, a);
                    idx.add(nk); open.add(new double[]{ idx.size()-1, tentative + h(ns, goal) });
                }
            }
        }
        return null;
    }

    private static boolean applicable(Action a, Map<String,Integer> s) {
        for (Map.Entry<String,Integer> e : a.pre.entrySet())
            if (s.getOrDefault(e.getKey(), 0) < e.getValue()) return false;
        return true;
    }
    private static Map<String,Integer> apply(Map<String,Integer> s, Action a) {
        Map<String,Integer> n = new HashMap<>(s);
        for (Map.Entry<String,Integer> e : a.eff.entrySet())
            n.merge(e.getKey(), e.getValue(), Integer::sum);
        return n;
    }
    private static boolean met(Map<String,Integer> s, Map<String,Integer> goal) {
        for (Map.Entry<String,Integer> e : goal.entrySet())
            if (s.getOrDefault(e.getKey(), 0) < e.getValue()) return false;
        return true;
    }
    private static double h(Map<String,Integer> s, Map<String,Integer> goal) {
        double d = 0;
        for (Map.Entry<String,Integer> e : goal.entrySet())
            d += Math.max(0, e.getValue() - s.getOrDefault(e.getKey(), 0));
        return d;
    }
    // per-var cap = highest threshold anyone needs (goal or any precondition) -> finite, lossless
    private static Map<String,Integer> caps(Map<String,Integer> goal, List<Action> actions) {
        Map<String,Integer> cap = new HashMap<>(goal);
        for (Action a : actions) for (Map.Entry<String,Integer> e : a.pre.entrySet())
            cap.merge(e.getKey(), e.getValue(), Math::max);
        return cap;
    }
    private static Map<String,Integer> clamp(Map<String,Integer> s, Map<String,Integer> cap) {
        Map<String,Integer> n = new HashMap<>();
        for (Map.Entry<String,Integer> e : s.entrySet()) {
            int c = cap.getOrDefault(e.getKey(), 1);
            int v = Math.min(e.getValue(), c);
            if (v != 0) n.put(e.getKey(), v);
        }
        return n;
    }
    private static String key(Map<String,Integer> s) {
        List<String> ks = new ArrayList<>(s.keySet()); java.util.Collections.sort(ks);
        StringBuilder b = new StringBuilder();
        for (String k : ks) if (s.get(k) != 0) b.append(k).append('=').append(s.get(k)).append(';');
        return b.toString();
    }
    private static List<Action> reconstruct(Map<String,String> ck, Map<String,Action> ca, String cur) {
        List<Action> path = new ArrayList<>();
        while (ca.containsKey(cur)) { path.add(0, ca.get(cur)); cur = ck.get(cur); }
        return path;
    }
}
