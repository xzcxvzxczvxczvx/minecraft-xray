"""Code-driven Minecraft schematic editor with a rendered preview (no GUI).

Workflow:
    bp = Blueprint()
    bp.box((0,0,0),(8,4,8), "stone_bricks", hollow=True)   # edit in code
    bp.door((4,1,0))
    bp.preview("preview.png")                               # SEE it (3D PNG, no game)
    bp.export("castle")                                     # -> schematics/castle.schem  (Baritone #build)

Coords: x (east), y (up), z (south). All region helpers are inclusive of both corners.
"""
import numpy as np
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

SCHEM_DIR = "C:/Users/user/prism/mc/schematics"

# block -> preview RGB (extend freely; unknown blocks get a stable hashed colour)
PALETTE = {
    "stone": "#8f8f8f", "stone_bricks": "#9a9a93", "cobblestone": "#7d7d7d",
    "oak_planks": "#b58b4c", "dark_oak_planks": "#3e2a14", "spruce_planks": "#6b4f2a",
    "oak_log": "#6e5a34", "glass": "#bfe6e6", "white_concrete": "#e8e8e8",
    "bricks": "#9a4a3a", "sandstone": "#dcd29a", "quartz_block": "#ece8e1",
    "grass_block": "#6aa84f", "dirt": "#7a5a3a", "water": "#3b6fd6", "glowstone": "#f6e08a",
}

def _norm(b):
    return b.split("[")[0].replace("minecraft:", "")

def block_color(b):
    n = _norm(b)
    if n in PALETTE:
        return PALETTE[n]
    h = abs(hash(n))
    return "#%02x%02x%02x" % (120 + h % 100, 120 + (h // 100) % 100, 120 + (h // 10000) % 100)


class Blueprint:
    def __init__(self):
        self.voxels = {}            # (x,y,z) -> "minecraft:block"

    # ---- primitives ----
    def set(self, pos, block):
        self.voxels[tuple(pos)] = self._fq(block)
        return self

    def remove(self, pos):
        self.voxels.pop(tuple(pos), None)
        return self

    def fill(self, p1, p2, block):
        b = self._fq(block)
        (x1, y1, z1), (x2, y2, z2) = self._order(p1, p2)
        for x in range(x1, x2 + 1):
            for y in range(y1, y2 + 1):
                for z in range(z1, z2 + 1):
                    self.voxels[(x, y, z)] = b
        return self

    def clear(self, p1, p2):                       # carve out a region (e.g. interior/doorway)
        (x1, y1, z1), (x2, y2, z2) = self._order(p1, p2)
        for x in range(x1, x2 + 1):
            for y in range(y1, y2 + 1):
                for z in range(z1, z2 + 1):
                    self.voxels.pop((x, y, z), None)
        return self

    def floor(self, p1, p2, block):
        (x1, y1, z1), (x2, _, z2) = self._order(p1, p2)
        return self.fill((x1, y1, z1), (x2, y1, z2), block)

    def walls(self, p1, p2, block):                # 4 vertical perimeter walls (no top/bottom)
        b = self._fq(block)
        (x1, y1, z1), (x2, y2, z2) = self._order(p1, p2)
        for y in range(y1, y2 + 1):
            for x in range(x1, x2 + 1):
                self.voxels[(x, y, z1)] = b; self.voxels[(x, y, z2)] = b
            for z in range(z1, z2 + 1):
                self.voxels[(x1, y, z)] = b; self.voxels[(x2, y, z)] = b
        return self

    def box(self, p1, p2, block, hollow=True):     # full cuboid or hollow shell (walls+floor+ceiling)
        if not hollow:
            return self.fill(p1, p2, block)
        (x1, y1, z1), (x2, y2, z2) = self._order(p1, p2)
        self.walls((x1, y1, z1), (x2, y2, z2), block)
        self.floor((x1, y1, z1), (x2, y2, z2), block)
        self.floor((x1, y2, z1), (x2, y2, z2), block)   # ceiling
        return self

    def door(self, pos, height=2):                 # carve a 1xH opening upward from pos
        x, y, z = pos
        for dy in range(height):
            self.voxels.pop((x, y + dy, z), None)
        return self

    def line(self, p1, p2, block):                 # 3D Bresenham
        b = self._fq(block)
        x1, y1, z1 = p1; x2, y2, z2 = p2
        dx, dy, dz = abs(x2 - x1), abs(y2 - y1), abs(z2 - z1)
        sx = 1 if x2 > x1 else -1; sy = 1 if y2 > y1 else -1; sz = 1 if z2 > z1 else -1
        x, y, z = x1, y1, z1
        n = max(dx, dy, dz)
        if n == 0:
            self.voxels[(x, y, z)] = b; return self
        ex = ey = ez = n / 2.0
        for _ in range(n + 1):
            self.voxels[(x, y, z)] = b
            ex -= dx
            if ex < 0: ex += n; x += sx
            ey -= dy
            if ey < 0: ey += n; y += sy
            ez -= dz
            if ez < 0: ez += n; z += sz
        return self

    def cylinder(self, center, r, h, block, axis="y"):
        b = self._fq(block); cx, cy, cz = center
        for dy in range(h):
            for a in range(-r, r + 1):
                for c in range(-r, r + 1):
                    if a * a + c * c <= r * r:
                        if axis == "y": self.voxels[(cx + a, cy + dy, cz + c)] = b
                        elif axis == "x": self.voxels[(cx + dy, cy + a, cz + c)] = b
                        else: self.voxels[(cx + a, cy + c, cz + dy)] = b
        return self

    def gable_roof(self, p1, footprint_block, block, axis="z"):  # simple triangular roof
        # p1 = (x0,y0,z0) front-left top-of-walls corner; footprint = (w,d)
        x0, y0, z0 = p1; w, d = footprint_block
        for step in range((min(w, d)) // 2 + 1):
            yy = y0 + step
            for x in range(x0 + step, x0 + w - step):
                for z in range(z0 + step, z0 + d - step):
                    if x in (x0 + step, x0 + w - 1 - step) or z in (z0 + step, z0 + d - 1 - step):
                        self.voxels[(x, yy, z)] = self._fq(block)
        return self

    # ---- info ----
    def bounds(self):
        xs = [p[0] for p in self.voxels]; ys = [p[1] for p in self.voxels]; zs = [p[2] for p in self.voxels]
        return (min(xs), min(ys), min(zs)), (max(xs), max(ys), max(zs))

    def materials(self):
        from collections import Counter
        return Counter(_norm(b) for b in self.voxels.values())

    # ---- preview (3D PNG, no game) ----
    def preview(self, path, elev=22, azim=-58):
        if not self.voxels:
            raise ValueError("empty blueprint")
        (mnx, mny, mnz), (mxx, mxy, mxz) = self.bounds()
        W, H, D = mxx - mnx + 1, mxy - mny + 1, mxz - mnz + 1
        filled = np.zeros((W, D, H), dtype=bool)            # (x, depth, up)
        colors = np.empty(filled.shape, dtype=object)
        for (x, y, z), b in self.voxels.items():
            ix, iy, iz = x - mnx, z - mnz, y - mny
            filled[ix, iy, iz] = True
            colors[ix, iy, iz] = block_color(b)
        fig = plt.figure(figsize=(8, 8))
        ax = fig.add_subplot(111, projection="3d")
        ax.voxels(filled, facecolors=colors, edgecolor="k", linewidth=0.25)
        ax.view_init(elev=elev, azim=azim)
        ax.set_box_aspect((W, D, H))
        ax.set_axis_off()
        fig.savefig(path, dpi=110, bbox_inches="tight")
        plt.close(fig)
        return path

    # ---- INTERACTIVE viewer (orbit/zoom/pan in a browser, code-edited) ----
    def view(self, path="C:/Users/user/prism/mc/blueprint.html"):
        import plotly.graph_objects as go
        # 8 corners + 12 triangles per block, one merged Mesh3d. MC y -> plot up axis.
        CUBE = [(0,0,0),(1,0,0),(1,1,0),(0,1,0),(0,0,1),(1,0,1),(1,1,1),(0,1,1)]
        TRIS = [(0,1,2),(0,2,3),(4,5,6),(4,6,7),(0,1,5),(0,5,4),
                (2,3,7),(2,7,6),(1,2,6),(1,6,5),(0,3,7),(0,7,4)]
        X, Y, Z, I, J, K, FC = [], [], [], [], [], [], []
        for (x, y, z), b in self.voxels.items():
            base = len(X)
            for (dx, dy, dz) in CUBE:
                X.append(x + dx); Y.append(z + dz); Z.append(y + dy)   # plot: (x, depth, up)
            c = block_color(b)
            for (a, bb, cc) in TRIS:
                I.append(base + a); J.append(base + bb); K.append(base + cc); FC.append(c)
        fig = go.Figure(go.Mesh3d(x=X, y=Y, z=Z, i=I, j=J, k=K, facecolor=FC, flatshading=True))
        fig.update_layout(scene=dict(aspectmode="data", xaxis_title="x", yaxis_title="z", zaxis_title="y"),
                          margin=dict(l=0, r=0, t=0, b=0), title="prism blueprint")
        fig.write_html(path, include_plotlyjs="cdn")
        return path

    # ---- NATIVE 3D GUI window (PyVista; orbit/zoom/pan with the mouse, real desktop window) ----
    def view3d(self, off_screen=False, screenshot=None):
        import pyvista as pv
        import numpy as np
        (mnx, mny, mnz), (mxx, mxy, mxz) = self.bounds()
        W, H, D = mxx - mnx + 1, mxy - mny + 1, mxz - mnz + 1     # x, up, depth
        ncells = W * D * H
        rgb = np.zeros((ncells, 3), dtype=np.uint8)
        mask = np.zeros(ncells, dtype=np.uint8)
        for (x, y, z), b in self.voxels.items():
            ix, iy, iz = x - mnx, z - mnz, y - mny                # x, depth, up
            ci = ix + iy * W + iz * (W * D)
            mask[ci] = 1
            h = block_color(b).lstrip("#")
            rgb[ci] = (int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16))
        grid = pv.ImageData(dimensions=(W + 1, D + 1, H + 1), spacing=(1, 1, 1), origin=(mnx, mnz, mny))
        grid.cell_data["rgb"] = rgb
        grid.cell_data["mask"] = mask
        filled = grid.threshold(0.5, scalars="mask")
        p = pv.Plotter(off_screen=off_screen, title="prism blueprint")
        p.add_mesh(filled, scalars="rgb", rgb=True, show_edges=True, edge_color="black", line_width=0.5)
        p.add_axes(); p.set_background("white")
        p.camera_position = "iso"
        # terrain-style = intuitive orbit: left-drag spins around the build, "up" stays up (no roll)
        try:
            p.enable_terrain_style(mouse_wheel_zooms=True, shift_pans=True)
        except Exception:
            pass
        if screenshot:
            p.screenshot(screenshot)
        if not off_screen:
            p.show()                                             # blocking interactive window
        else:
            p.close()
        return screenshot

    # ---- export to .schem for Baritone #build ----
    def export(self, name, outdir=SCHEM_DIR):
        import mcschematic
        s = mcschematic.MCSchematic()
        (mnx, mny, mnz), _ = self.bounds()
        for (x, y, z), b in self.voxels.items():
            s.setBlock((x - mnx, y - mny, z - mnz), b)
        cands = [v for v in dir(mcschematic.Version)
                 if v.startswith("JE_1_21") and not any(t in v for t in ("PRE", "RC", "SNAPSHOT"))]
        ver = getattr(mcschematic.Version, sorted(cands)[-1])
        s.save(outdir, name, ver)
        return f"{outdir}/{name}.schem"

    # ---- helpers ----
    @staticmethod
    def _fq(b):
        b = b if b.startswith("minecraft:") else "minecraft:" + b
        return b if "[" in b else b           # keep block-states if given

    @staticmethod
    def _order(p1, p2):
        return ((min(p1[0], p2[0]), min(p1[1], p2[1]), min(p1[2], p2[2])),
                (max(p1[0], p2[0]), max(p1[1], p2[1]), max(p1[2], p2[2])))


if __name__ == "__main__":
    # demo: a small house, previewed + exported
    bp = Blueprint()
    bp.box((0, 0, 0), (6, 4, 6), "stone_bricks", hollow=True)   # shell
    bp.clear((1, 1, 1), (5, 3, 5))                              # hollow interior
    bp.door((3, 1, 0))                                          # front doorway
    bp.set((1, 3, 0), "glass"); bp.set((5, 3, 0), "glass")      # two windows
    bp.preview("C:/Users/user/prism/mc/blueprint_preview.png")
    print("materials:", dict(bp.materials()))
    print("interactive:", bp.view())
    print("exported:", bp.export("house2"))
