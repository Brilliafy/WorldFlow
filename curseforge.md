# WorldFlow

**WARNING: HARD MUTUAL DEPENDENCY, EXCLUSIVE TARGET & EXPERIMENTAL DISCLAIMER**

*Project status: indefinite hiatus (no longer actively maintained, though all previously reported chunk/dimension corruption issues are resolved and performance is solid).*

All three Flow mods MUST be installed together. Removing any one stops startup:
- **[WorldFlow](https://github.com/Brilliafy/WorldFlow)** (`worldflow`) **REQUIRES** both **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** (`openterraingenerator`) and **[ChunkFlow](https://github.com/Brilliafy/ChunkFlow)** (`chunkflow`).
- **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** and **[ChunkFlow](https://github.com/Brilliafy/ChunkFlow)** both **REQUIRE** **WorldFlow** (stock `OpenTerrainGenerator 9.7` is rejected at startup).
- Enforced directly in the JARs via acyclic Forge `required-after` ordering (`openterraingenerator` -> `chunkflow` -> `worldflow`) plus runtime `MissingModsException` checks in `FMLPreInitializationEvent`.

**Made EXCLUSIVELY for `RLCraft Dregora v1.2.0-beta-3.1`.**

**ALWAYS BACK UP YOUR WORLDS before installing or updating.** Tested across **Overworld, Nether, The End, Lost Cities, The Aether, and The Underneath**, but still **should be considered experimental**.

---

WorldFlow re-engineers Minecraft 1.12.2 world generation for Cleanroom and Forge. It runs terrain generation, carving, feature decoration, cross-chunk lighting, and chunk packet encoding concurrently across CPU cores while keeping outputs deterministic and free of cascading freezes, deadlocks, or thread-safety corruption.

All previously reported chunk, tree, lighting, and dimension-switch corruption issues are resolved across **Overworld, Nether, The End, The Aether, The Underneath, and Lost Cities**.

## Core Architecture & Latest Scheduler Upgrades

WorldFlow splits chunk generation into decoupled stages (`BASE -> CARVERS -> FEATURES -> FEATURES_DONE -> 3x3 Barrier -> LIGHT -> SPacketChunkData -> FULL`) drained across a lock-free 3-tier `GenerationWorkerPool` (`lightLane` > `baseLane` > `FEATURES` shards) with priority-ordered queues and `LongAdder` hot counters. `SpawnBurstCoordinator` drives an initial radial spawn-burst starting strictly at the player's chunk (`ring 0`) and expanding outward ring-by-ring to `min(viewDistance, 6)` (with a 15s timeout fallback), then transitions cleanly back to normal `PLAYER` priority and forward-cone scheduling.

`AsyncRegionLock` uses asymmetric non-blocking read/write ownership with FIFO writer fairness so `LIGHT` passes at Chebyshev distance 2 execute concurrently, backed by per-dimension deferred lock queues with `ThreadLocal` scratch buffers. `parkedFeaturesDoneSet` and `publishableSet` replace full `inFlight` scans, `refreshPendingPrioritiesIfNeeded` runs in `O(worlds * players)`, `StatusHolder.inPublishQueue` makes publish dedup `O(1)`, and `PublishManager` performs same-tick admission refill with a global 16 packet/tick send budget (temporarily boosted to 24 packets / 6 ms during `ring <= 2` burst).

Additional systems include `CanonicalOrder` and lazy sparse LWW conflict resolution in `ProtoChunk` and `CascadeBlockBuffer`, Starlight-style `FlatLightPropagator` and `LightDeltaBuffer`, `ThreadLocalWorldView` with a 16-bit vertical section RYOW mask, off-thread `AsyncChunkPacketBuilder`, bounded async `TeleporterMixin` dimension returns, ZGC-aware `MemoryBudget`, vectorized branchless Perlin noise, gentle idle-only background pre-generation, and optional `DeadlockAndStallDetector`/`SilentErrorTracker` diagnostics (all trace logs default to `false` in release builds).

## Supported Mods and Optimizations (30 Mixin Configs, 148 Classes)

Every third-party integration loads conditionally only when its mod is installed:

| Category | Mods Optimized |
| :--- | :--- |
| **World Engines & Dimensions** | `OTG-Flow` & `DregoraRL`, `BetterNether`, `VerticallyStackedDimensions` (DimStack), `The Aether` (`aether_legacy`), `Lost Cities`, `Biomes O' Plenty`, `BetterCaves`, `BetterMineshafts`, `YungsLaw`, `NuclearCraft` |
| **Trees, Decor & Structures** | `DynamicTrees` (+ BOP, DefiledLands, Quark, Aether, Traverse addons), `Recurrent Complex`, `RLTweaker`, `Doomlike Dungeons`, `Roguelike Dungeons` (Fnar), `BattleTowers`, `Ice and Fire`, `Quark`, `CoralReef`, `IllagersPlus`, `Arachnid`, `Charm` |
| **Mobs, Environment & Compat** | `Lycanites Mobs`, `SRParasites`, `SereneSeasons`, `SnowRealMagic`, `Alfheim`, `NoiseThreader`, `UniversalTweaks`, `FancyMenu` (client FD-leak fix under ZGC) |

## Latest Measured Wins

**Pass 5 live DregoraRL trace** (Cleanroom, Java 25, ZGC, 8 GB heap, `WorldFlow 1.0.3` + `ChunkFlow 1.0.1` + `OTG-Flow v9.7.1V`):

| Metric | Prior Baseline | Pass 5 Latest | Change |
| :--- | :---: | :---: | :---: |
| **`BO4Plot` wait total / max** | `257,966 ms` / `13,085.2 ms` | `74,152 ms` / `3,924.4 ms` | **-71% / -70%** |
| **`BO4Plot` hold total / max** | `60,916 ms` / `12,810.8 ms` | `25,268 ms` / `3,702.8 ms` | **-59% / -71%** |
| **`CustomObjectCollection` load total** | `173,196 ms` | `82,583 ms` | **-52%** |
| **`TreeGen` / `CustomObjectGen`** | `64,727 ms` / `82,636 ms` | `28,276 ms` / `16,916 ms` | **-56% / -80%** |
| **Average `doPop` per chunk** | `190.7 ms` | `135.7 ms` | **-29%** |
| **`AsyncRegionLock` contention** | n/a | `4,270 / 4,270` immediate (`cont=0`) | **0% contention** |
| **Errors / serial fallbacks** | n/a | `err=0`, `SerialFB=0` | **Zero errors** |

On controlled radius-32 tests (4,225 chunks, Forge `14.23.5.2864`, 4C/8T), WorldFlow hits **140.0 chunks/s** on default OTG terrain (vs 119.3 chunks/s stock OTG and 107.4 chunks/s vanilla no-mods) and **80.3 chunks/s** on cold DregoraRL terrain (vs stock OTG crashing/deadlocking). All **79 / 79** formal `model_check.py` checks and `verify_mixins.py` (148 mixin classes, 30 configs, 99 SRG refmap entries, 83 OTG-Flow ABI refs) pass.

## Installation and Key Defaults

Requires Minecraft `1.12.2`, Cleanroom `0.6.x+` (recommended) or Forge `14.23.5.2864+`, MixinBooter `10.2+` (`11.8+` on plain Forge), and **all three jars installed together**:
- `worldflow-1.0.3.jar`
- `chunkflow-1.0.1.jar` ([ChunkFlow](https://github.com/Brilliafy/ChunkFlow))
- `OTG-Flow-1.12.2-v9.7.1V.jar` ([OTG-Flow](https://github.com/Brilliafy/OTG-Flow))

Key `config/worldflow.cfg` defaults: `Enable Parallel Generation=true`, `Enable Async Region Locking=true`, `Decouple Light Stage=true`, `Enable Async Chunk Send=true`, `Enable Initial Radial Spawn=true`, `Initial Radial Spawn Radius=6`, `Enable Biome Prefetcher=false`, `Enable Trace Logging=false`, `enableCascadeFix=true`, `Branchless Gradients=true`.

Use `/worldflow` for `noise`, `cascade`, `pregen`, `pipeline`, `bench`, `otgstats`, `hashchunk`, `dumpchunk`, `diffarea`, `unloadarea`, and `probe`. Licensed under **GPL-3.0**. Source on [GitHub](https://github.com/Brilliafy/WorldFlow).
