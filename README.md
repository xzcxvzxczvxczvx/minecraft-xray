# prism — Minecraft world-scanner & autonomous miner (research)

A from-scratch Java tooling project for a Minecraft client I run on my own server: it reads the live
world state, renders what it finds, and drives the character autonomously. Built to learn JVM bytecode
instrumentation, 3D math, and pathfinding. The injection glue and host-specific wiring are intentionally
omitted.

## What's interesting here
- **World scan** (`prism/World.java`, `Boxes.java`) — reads block state around the player and matches
  against an ore set resolved from live runtime mappings.
- **ESP rendering** (`Esp.java`, `gl_overlay.cpp`) — a top-down radar and an in-game OpenGL box overlay
  drawn by hooking `SwapBuffers` (MinHook), transforming each ore cube's 8 corners into camera
  tangent-space with jitter smoothing.
- **Autonomous miner** (`AutoMiner.java`, `Miner.java`, `Navigator.java`, `Pathfinder.java`) — a
  two-phase walk-to-column then mining-descent planner with self-extraction when wedged.
- **GOAP layer** (`Goap.java`, `GoapAgent.java`) — goal-oriented action planning over the above.
- **Blueprint tooling** (`blueprint.py`) — a code-driven schematic editor with a 3D preview.

## Stack
Java (runtime-resolved mappings, no Mixin), a little C++ for the GL hook, Python for the blueprint viewer.
Runs against my own test server only.
