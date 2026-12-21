# Generate a small single-material house .schem for Baritone #build testing.
# 5x5 footprint, 3-high walls with a doorway, floor + flat roof, all stone bricks
# (one block type -> trivial for Baritone to build in creative from one hotbar slot).
import mcschematic

OUT = "C:/Users/user/prism/mc/schematics"
BLOCK = "minecraft:stone_bricks"
AIR = "minecraft:air"
W = 5        # footprint width/depth
WALL_H = 3   # wall height above the floor

s = mcschematic.MCSchematic()

# floor (y=0)
for x in range(W):
    for z in range(W):
        s.setBlock((x, 0, z), BLOCK)

# perimeter walls (y = 1..WALL_H)
for y in range(1, WALL_H + 1):
    for x in range(W):
        for z in range(W):
            if x in (0, W - 1) or z in (0, W - 1):
                s.setBlock((x, y, z), BLOCK)

# doorway in the front wall (z=0), center column, 2 tall
s.setBlock((2, 1, 0), AIR)
s.setBlock((2, 2, 0), AIR)

# flat roof (y = WALL_H + 1)
for x in range(W):
    for z in range(W):
        s.setBlock((x, WALL_H + 1, z), BLOCK)

# pick the highest stable 1.21 data version available in this mcschematic build
cands = [v for v in dir(mcschematic.Version)
         if v.startswith('JE_1_21') and not any(t in v for t in ('PRE', 'RC', 'SNAPSHOT'))]
ver = getattr(mcschematic.Version, sorted(cands)[-1]) if cands else \
      getattr(mcschematic.Version, [v for v in dir(mcschematic.Version) if v.startswith('JE_1_21')][-1])

s.save(OUT, "house", ver)
print("saved house.schem with", ver)
