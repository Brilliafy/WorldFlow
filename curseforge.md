# WorldFlow

**Deterministic Parallel World Generation, Starlight-Style Lighting, Cascade Elimination & Deep Mod Optimization for Minecraft 1.12.2**

WorldFlow re-engineers Minecraft 1.12.2 world generation for Cleanroom and Forge. It runs terrain generation, carving, feature decoration, cross-chunk lighting, and chunk packet encoding concurrently across CPU cores while keeping outputs deterministic and free of cascading freezes, deadlocks, or thread-safety corruption.

All previously reported chunk, tree, lighting, and dimension-switch corruption issues are resolved. WorldFlow is verified across **Overworld, Nether, The End, The Aether, The Underneath, and Lost Cities**. Pair it with **[ChunkFlow](https://www.curseforge.com/minecraft/mc-mods/chunkflow)** (lock-free region I/O and async NBT saving) and **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** (concurrency-hardened OpenTerrainGenerator) for complete end-to-end performance.

## Core Architecture

WorldFlow separates chunk generation into decoupled stages (`BASE -> CARVERS -> FEATURES -> FEATURES_DONE -> 3x3 Barrier -> LIGHT -> SPacketChunkData -> FULL`) drained across a lock-free 3-tier `GenerationWorkerPool` (`lightLane` > `baseLane` > `FEATURES` shards). `AsyncRegionLock` uses asymmetric non-blocking read/write ownership with FIFO writer fairness so `LIGHT` passes at Chebyshev distance 2 execute concurrently. `CanonicalOrder` and lazy sparse LWW conflict resolution in `ProtoChunk` and `CascadeBlockBuffer` keep cross-chunk block, TileEntity, entity, and tick ordering deterministic while eliminating cascading chunk-load death spirals.

Additional systems include a Starlight-style `FlatLightPropagator` and `LightDeltaBuffer` for seamless cross-chunk lighting, `ThreadLocalWorldView` with a 16-bit vertical section RYOW mask, off-thread `AsyncChunkPacketBuilder` with a global 16 packet/tick send budget, player-first forward-cone scheduling, bounded async `TeleporterMixin` dimension returns, ZGC-aware `MemoryBudget`, vectorized branchless Perlin noise, gentle idle-only background pre-generation, and optional `DeadlockAndStallDetector`/`SilentErrorTracker` diagnostics (all trace logs default to `false` in release builds).

## Supported Mods and Optimizations (30 Mixin Configs, 148 Classes)

Every third-party integration loads conditionally only when its mod is installed:

| Category | Mods Optimized |
| :--- | :--- |
| **World Engines & Dimensions** | `OTG-Flow` & `DregoraRL`, `BetterNether`, `VerticallyStackedDimensions` (DimStack), `The Aether` (`aether_legacy`), `Lost Cities`, `Biomes O' Plenty`, `BetterCaves`, `BetterMineshafts`, `YungsLaw`, `NuclearCraft` |
| **Trees, Decor & Structures** | `DynamicTrees` (+ BOP, DefiledLands, Quark, Aether, Traverse addons), `Recurrent Complex`, `RLTweaker`, `Doomlike Dungeons`, `Roguelike Dungeons` (Fnar), `BattleTowers`, `Ice and Fire`, `Quark`, `CoralReef`, `IllagersPlus`, `Arachnid`, `Charm` |
| **Mobs, Environment & Compat** | `Lycanites Mobs`, `SRParasites`, `SereneSeasons`, `SnowRealMagic`, `Alfheim`, `NoiseThreader`, `UniversalTweaks`, `FancyMenu` (client FD-leak fix under ZGC) |

## Measured Benchmarks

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

On controlled radius-32 tests (4,225 chunks, Forge `14.23.5.2864`, 4C/8T), WorldFlow hits **140.0 chunks/s** on default OTG terrain (vs 119.3 chunks/s stock OTG and 107.4 chunks/s vanilla no-mods) and **80.3 chunks/s** on cold DregoraRL terrain (vs stock OTG crashing/deadlocking). All **75 / 75** formal `model_check.py` checks and `verify_mixins.py` checks pass.

## Installation and Key Defaults

Requires Minecraft `1.12.2`, Cleanroom `0.6.x+` (recommended) or Forge `14.23.5.2864+`, and MixinBooter `10.2+` (`11.8+` on plain Forge). Key `config/worldflow.cfg` defaults: `Enable Parallel Generation=true`, `Enable Async Region Locking=true`, `Decouple Light Stage=true`, `Enable Async Chunk Send=true`, `Enable Biome Prefetcher=false`, `Enable Trace Logging=false`, `enableCascadeFix=true`, `Branchless Gradients=true`.

Use `/worldflow` for `noise`, `cascade`, `pregen`, `pipeline`, `bench`, `otgstats`, `hashchunk`, `dumpchunk`, `diffarea`, `unloadarea`, and `probe`. Licensed under **GPL-3.0**. Source on [GitHub](https://github.com/Brilliafy/WorldFlow).
