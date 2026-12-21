package prism;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

// Phase 1e -- A* over the block grid. Finds a WALKABLE route of waypoints from start
// to goal, routing around obstacles, stepping up one block, and dropping down (<=3,
// no fall damage). The Navigator walks each leg (A* picks the waypoints, walkTo walks
// between them). v1 is walk-only (no mining moves yet); a node is a standable feet
// position (feet+head air, solid block below). Cost = path length; heuristic h =
// straight-line distance to goal (admissible -> shortest path). Node cap bounds runtime.
public class Pathfinder {
    private final World w;
    public Pathfinder(Mappings m, ClassLoader loader) throws Exception {
        this.w = new World(m, loader, new String[0]);
    }

    private boolean air(int x, int y, int z) { try { return w.isAir(x, y, z); } catch (Throwable t) { return false; } }
    private boolean passable(int x, int y, int z) { return air(x, y, z) && air(x, y + 1, z); }   // 2-tall clearance
    private boolean standable(int x, int y, int z) { return passable(x, y, z) && !air(x, y - 1, z); } // + solid floor

    /** First standable feet-Y at (x,z), searching down from yTop. -1 if none. */
    public int groundAt(int x, int z, int yTop, int yBottom) {
        for (int y = yTop; y >= yBottom; y--) if (standable(x, y, z)) return y;
        return -1;
    }

    /** Like groundAt but skips thin FOLIAGE (tree canopy = a leaf block with air under it): requires
     *  the two blocks below the stand to be solid, so we target real ground, not a treetop. Falls back
     *  to groundAt if nothing qualifies. */
    public int groundSolid(int x, int z, int yTop, int yBottom) {
        for (int y = yTop; y >= yBottom; y--)
            if (standable(x, y, z) && !air(x, y - 2, z)) return y;        // solid for 2 below = real ground
        return groundAt(x, z, yTop, yBottom);
    }

    private static final int[][] DIRS = { {1,0}, {-1,0}, {0,1}, {0,-1} };
    private static final double DIG = 4.0;   // cost per block mined (>1 walk: tunnel only when shorter)
    // Max safe drop. Vanilla caps at 3 (fall damage); on our OWN-SERVER creative there is no fall
    // damage, so allow big drops -> the pather can walk OFF a tall tree/cliff down to the ground.
    private static final int MAX_DROP = 24;
    private boolean mining = false;          // when true, neighbours may mine through blocks
    private double weight = 1.0;             // A* heuristic weight (1=optimal; >1=greedy, fewer nodes)

    /** A* that may TUNNEL through blocks (mining-move neighbours) to reach a buried goal. */
    public List<int[]> findMining(int sx,int sy,int sz, int gx,int gy,int gz, int maxNodes, double goalTol) {
        mining = true; weight = 3.0;         // long tunnels: bias hard toward the goal (drive straight down)
        try { return find(sx,sy,sz, gx,gy,gz, maxNodes, goalTol); }
        finally { mining = false; weight = 1.0; }
    }

    public List<int[]> find(int sx, int sy, int sz, int gx, int gy, int gz, int maxNodes) {
        return find(sx, sy, sz, gx, gy, gz, maxNodes, 1.5);
    }

    /** A* path of feet-positions start..goal, or null if none within maxNodes. Succeeds on
     *  reaching ANY node within goalTol of the goal (navigation wants "get near here", and
     *  the goal cell may sit just off the walkable surface). */
    public List<int[]> find(int sx, int sy, int sz, int gx, int gy, int gz, int maxNodes, double goalTol) {
        String start = key(sx, sy, sz), goal = key(gx, gy, gz);
        Map<String,double[]> nodes = new HashMap<>();      // key -> {x,y,z}
        Map<String,String> cameFrom = new HashMap<>();
        Map<String,Double> g = new HashMap<>();
        PriorityQueue<double[]> open = new PriorityQueue<>((a,b) -> Double.compare(a[3], b[3])); // {x,y,z,f}
        g.put(start, 0.0);
        open.add(new double[]{ sx, sy, sz, weight * h(sx,sy,sz, gx,gy,gz) });
        nodes.put(start, new double[]{ sx, sy, sz });
        int expanded = 0; double bestH = Double.MAX_VALUE; String bestKey = start; int[] bestNode = {sx,sy,sz}; int totalNbrs = 0;

        while (!open.isEmpty() && expanded < maxNodes) {
            double[] cur = open.poll();
            int cx = (int)cur[0], cy = (int)cur[1], cz = (int)cur[2];
            String ck = key(cx, cy, cz);
            double hh = h(cx,cy,cz, gx,gy,gz);
            if (ck.equals(goal) || hh <= goalTol) return reconstruct(cameFrom, nodes, ck);
            expanded++;
            double cg = g.getOrDefault(ck, Double.MAX_VALUE);
            if (hh < bestH) { bestH = hh; bestKey = ck; bestNode = new int[]{cx,cy,cz}; }

            java.util.List<double[]> nbrs = neighbors(cx, cy, cz);
            totalNbrs += nbrs.size();
            for (double[] nb : nbrs) {
                int nx=(int)nb[0], ny=(int)nb[1], nz=(int)nb[2]; double step=nb[3];
                String nk = key(nx, ny, nz);
                double tentative = cg + step;
                if (tentative < g.getOrDefault(nk, Double.MAX_VALUE)) {
                    cameFrom.put(nk, ck);
                    g.put(nk, tentative);
                    nodes.put(nk, new double[]{ nx, ny, nz });
                    // WEIGHTED A* (f = g + W*h): W>1 biases toward the goal so long tunnels don't
                    // fan out sideways and exhaust the node budget. Slightly suboptimal, far faster.
                    open.add(new double[]{ nx, ny, nz, tentative + weight * h(nx,ny,nz, gx,gy,gz) });
                }
            }
        }
        Client.log(String.format("prism A* diag: expanded=%d avgNbrs=%.1f bestH=%.1f bestNode[%d,%d,%d] startStandable=%b",
                expanded, expanded>0?(double)totalNbrs/expanded:0, bestH, bestNode[0], bestNode[1], bestNode[2], standable(sx,sy,sz)));
        // COST BACKOFF (Baritone-style): no full path within budget -> return the partial path to the
        // CLOSEST node reached, so the bot makes progress toward the goal and the caller re-plans from
        // there (incrementally tunnels deep ore instead of failing outright). Null only if no progress.
        if (!bestKey.equals(start)) return reconstruct(cameFrom, nodes, bestKey);
        return null;
    }

    // legal moves from a standable feet-position (4-connected): flat walk / step-up / drop<=3,
    // plus (mining mode) tunnel moves that break blocks to advance.
    private List<double[]> neighbors(int x, int y, int z) {
        List<double[]> out = new ArrayList<>(16);
        for (int[] d : DIRS) {
            int nx = x + d[0], nz = z + d[1];
            // step up one (needs head clearance above current + a standable spot one up)
            if (standable(nx, y + 1, nz) && air(x, y + 2, z)) { out.add(new double[]{ nx, y+1, nz, 1.5 }); continue; }
            // walk into the column, then fall to the first floor within 3 below
            if (passable(nx, y, nz)) {
                int ny = y;
                while (ny - 1 > y - (MAX_DROP + 1) && air(nx, ny - 1, nz)) ny--;
                if (!air(nx, ny - 1, nz) && passable(nx, ny, nz))
                    out.add(new double[]{ nx, ny, nz, 1.0 + (y - ny) * 0.3 });
            }
        }
        if (mining) digNeighbors(x, y, z, out);
        return out;
    }

    // mining moves: advance into feet+head we can BREAK, keeping a solid floor to stand on.
    // Horizontal at y / y+1 (staircase up through ground) / y-1 (staircase down); plus straight
    // down. Floor below the target must stay solid (we don't mine our own support out). Cost adds
    // DIG per block broken so A* tunnels only when the dug route is genuinely shorter.
    private void digNeighbors(int x, int y, int z, List<double[]> out) {
        for (int[] d : DIRS) {
            int nx = x + d[0], nz = z + d[1];
            for (int ny : new int[]{ y, y - 1, y + 1 }) {
                if (air(nx, ny - 1, nz)) continue;             // need solid floor at target (no fall)
                int digs = (air(nx, ny, nz) ? 0 : 1) + (air(nx, ny + 1, nz) ? 0 : 1);
                if (ny == y + 1 && !air(x, y + 2, z)) digs++;  // head clearance to step up
                if (digs == 0) continue;                       // pure walk already added above
                out.add(new double[]{ nx, ny, nz, 1.0 + digs * DIG + (ny > y ? 0.5 : 0) });
            }
        }
        if (!air(x, y - 2, z))                                 // mine the block below, drop in (floor below stays solid)
            out.add(new double[]{ x, y - 1, z, 1.0 + DIG });
    }

    private static double h(int x,int y,int z, int gx,int gy,int gz) {
        double dx=gx-x, dy=gy-y, dz=gz-z; return Math.sqrt(dx*dx + dy*dy + dz*dz);
    }
    private static String key(int x,int y,int z){ return x + "," + y + "," + z; }

    private static List<int[]> reconstruct(Map<String,String> cameFrom, Map<String,double[]> nodes, String cur) {
        List<int[]> path = new ArrayList<>();
        while (cur != null) {
            double[] n = nodes.get(cur);
            path.add(0, new int[]{ (int)n[0], (int)n[1], (int)n[2] });
            cur = cameFrom.get(cur);
        }
        return path;
    }
}
