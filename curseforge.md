> **⚠️ WARNING: UNMAINTAINED / HARD MUTUAL DEPENDENCY / EXPERIMENTAL**
>
> **Project status: indefinite hiatus.** This project is no longer actively maintained. No further updates, feature additions, or bug fixes are planned, and the repository is archived and read-only. Anyone is welcome to fork it under the terms of GPL-3.0. All previously reported chunk, tree, lighting, and dimension-switch corruption issues are resolved, and performance is solid.
>
> **All three Flow mods MUST be installed together (removing any one prevents startup):**
> - **WorldFlow** (`worldflow`) requires both **[OTG-Flow](https://www.curseforge.com/minecraft/mc-mods/openterraingenerator-flow-edition)** (`openterraingenerator`) and **[ChunkFlow](https://www.curseforge.com/minecraft/mc-mods/chunkflow)** (`chunkflow`).
> - **OTG-Flow** and **ChunkFlow** both require **WorldFlow**. Stock `OpenTerrainGenerator 9.7` is rejected at startup.
> - Enforced directly in the JARs via acyclic Forge `required-after` ordering (`openterraingenerator` -> `chunkflow` -> `worldflow`) plus runtime `MissingModsException` checks in `FMLPreInitializationEvent`.
>
> **Made EXCLUSIVELY for `RLCraft Dregora v1.2.0-beta-3.1`.**
>
> **ALWAYS BACK UP YOUR WORLDS before installing or updating.** Tested across **Overworld, Nether, The End, Lost Cities, The Aether, and The Underneath**, but it should still be considered **experimental**.

---

<div align="center">
  <table style="display: inline-table; border: 1px solid #3b82f6; border-radius: 8px; background-color: rgba(59, 130, 246, 0.08); padding: 8px 16px; margin: 12px auto;">
    <tr>
      <td style="vertical-align: middle; padding-right: 12px;">
        <a href="https://www.curseforge.com/minecraft/mc-mods/chunkflow">
          <img src="https://raw.githubusercontent.com/Brilliafy/ChunkFlow/main/logo.png" width="36" height="36" alt="ChunkFlow Logo" style="border-radius: 6px; vertical-align: middle;" />
        </a>
      </td>
      <td style="vertical-align: middle; text-align: left; font-size: 14px;">
        ⚡ <b>Required Suite:</b> Install together with <b><a href="https://www.curseforge.com/minecraft/mc-mods/chunkflow">ChunkFlow</a></b> and <b><a href="https://www.curseforge.com/minecraft/mc-mods/openterraingenerator-flow-edition">OTG-Flow</a></b> for lock-free disk I/O, smooth exploration, and zero worldgen freezes!
      </td>
    </tr>
  </table>
</div>

# WorldFlow

**Next-Generation Parallel World Generation, Starlight-Style Lighting, Cascade Elimination & Deep Mod Optimization for Minecraft 1.12.2**

---

## 🌍 What is WorldFlow?

**WorldFlow** is an advanced parallel world-generation engine for **Minecraft 1.12.2** (running on **Cleanroom** or **Minecraft Forge**). It moves terrain generation, carving, feature decoration, cross-chunk lighting, and chunk packet encoding off the server tick thread while preserving deterministic, single-threaded-equivalent results.

Generating new terrain in heavy 1.12.2 modpacks like **RLCraft Dregora** has historically caused catastrophic TPS drops, tick freezes, and lighting seams. **WorldFlow solves these problems at their root**, hitting **140.0 chunks/s** on default OTG terrain (4,225 chunks in 30.29 s, Forge `14.23.5.2864`, 4C/8T) and **80.3 chunks/s** on cold DregoraRL terrain without stalling game ticks.

---

## ⚡ The Problems WorldFlow Solves

- **The Cascading Worldgen Death Spiral:** Structures and trees crossing chunk borders trigger synchronous recursive loads of unloaded neighbor chunks. On complex modpacks, one structure can cascade into 50+ chunks and freeze the server for seconds.
- **Scalar Noise Bottlenecks:** Computing Perlin noise eats a huge slice of CPU time during terrain generation using scalar nested loops and branching logic.
- **Single-Threaded Main-Thread Generation:** Vanilla and Forge run terrain, decoration, lighting, and packet serialization on the server tick thread, blocking entities and player actions whenever someone explores.
- **Unoptimized Third-Party Worldgen Mods:** Heavy mods like BetterNether, DynamicTrees, YungsLaw, BetterCaves, Lost Cities, and SRParasites allocate millions of short-lived objects or carry race conditions under parallel generation.

---

## 🌟 Key Features

- **🚀 Decoupled 3-Tier Parallel Pipeline:** Splits generation into `BASE -> CARVERS -> FEATURES -> FEATURES_DONE -> 3x3 Barrier -> LIGHT -> SPacketChunkData -> FULL`, drained across a lock-free `GenerationWorkerPool` (`lightLane` > `baseLane` > `FEATURES` shards) with priority-ordered queues and `LongAdder` hot counters.
- **🧭 Radial Spawn-Burst Coordinator:** On initial world join, `SpawnBurstCoordinator` generates strictly outward from the player's own chunk (`ring 0`) up to `min(viewDistance, 6)` (15 s timeout fallback), then transitions cleanly back to normal `PLAYER` priority and forward-cone scheduling.
- **🔓 Asymmetric Non-Blocking `AsyncRegionLock`:** FIFO writer fairness lets decoupled `LIGHT` passes at Chebyshev distance 2 run in parallel, backed by per-dimension deferred lock queues with `ThreadLocal` scratch buffers, `parkedFeaturesDoneSet`, and `publishableSet` (no full `inFlight` scans).
- **🛡️ Cross-Chunk Cascade Staging & RYOW CRDT:** `CanonicalOrder` and lazy sparse LWW resolution converge cross-chunk writes inside `3x3` `ProtoChunk` neighbors, while unloaded writes enter `CascadeBlockBuffer` (persisted to `cascade_staging.dat`). `ThreadLocalWorldView` pairs a staged overlay with a 16-bit vertical section mask so DynamicTrees and YungsLaw see exact prior writes without locking live chunks.
- **💡 Starlight-Style Lighting & Off-Thread Packets:** `FlatLightPropagator` and `LightDeltaBuffer` eliminate border seams and `BlockPos` churn. `AsyncChunkPacketBuilder` pre-encodes `SPacketChunkData` off-thread, and `PublishManager` enforces a global 16 packet/tick budget (boosted to 24 / 6 ms during `ring <= 2` burst) with same-tick admission refill.
- **⚡ Vectorized Branchless Noise Engine:** Re-engineers `NoiseGeneratorImproved` with branchless gradient math, **100% bit-identical** to vanilla terrain generation.
- **🛌 Gentle Budgeted Background Pre-Generator:** Fills rings between `innerRadiusChunks` (12) and `radiusChunks` (32) during spare tick time when players are idle and tick time stays below 45 ms.
- **🧠 ZGC-Aware Memory Budget & Clean Diagnostics:** `MemoryBudget` excludes concurrent ZGC cycles from STW pause ratios, `TeleporterMixin` avoids synchronous End/dimension-return stalls, and optional `DeadlockAndStallDetector` / `SilentErrorTracker` diagnostics stay quiet (`false`) in release builds.

---

## 🧩 Supported Mods & Optimizations (30 Mixin Configs, 148 Classes)

Every third-party integration loads conditionally only when its mod is installed:

| Category | Mods Optimized |
| :--- | :--- |
| **World Engines & Dimensions** | `OTG-Flow` & `DregoraRL`, `BetterNether`, `VerticallyStackedDimensions` (DimStack), `The Aether` (`aether_legacy`), `Lost Cities`, `Biomes O' Plenty`, `BetterCaves`, `BetterMineshafts`, `YungsLaw`, `NuclearCraft` |
| **Trees, Decor & Structures** | `DynamicTrees` (+ BOP, DefiledLands, Quark, Aether, Traverse addons), `Recurrent Complex`, `RLTweaker`, `Doomlike Dungeons`, `Roguelike Dungeons` (Fnar), `BattleTowers`, `Ice and Fire`, `Quark`, `CoralReef`, `IllagersPlus`, `Arachnid`, `Charm` |
| **Mobs, Environment & Compat** | `Lycanites Mobs`, `SRParasites`, `SereneSeasons`, `SnowRealMagic`, `Alfheim`, `NoiseThreader`, `UniversalTweaks`, `FancyMenu` (client FD-leak fix under ZGC) |

---

## 📊 Performance & Validation

**Pass 5 Live DregoraRL Multi-Dimension Trace** (Cleanroom, Java 25, ZGC, 8 GB heap, `WorldFlow 1.0.3` + `ChunkFlow 1.0.1` + `OTG-Flow v9.7.1V`):

| Metric | Prior Baseline | Pass 5 Latest | Change |
| :--- | :---: | :---: | :---: |
| **`BO4Plot` lock wait total / max** | `257,966 ms` / `13,085.2 ms` | **`74,152 ms` / `3,924.4 ms`** | **-71% / -70%** |
| **`BO4Plot` lock hold total / max** | `60,916 ms` / `12,810.8 ms` | **`25,268 ms` / `3,702.8 ms`** | **-59% / -71%** |
| **`CustomObjectCollection` load total** | `173,196 ms` | **`82,583 ms`** | **-52%** |
| **`TreeGen` / `CustomObjectGen` total** | `64,727 ms` / `82,636 ms` | **`28,276 ms` / `16,916 ms`** | **-56% / -80%** |
| **Average `doPop` per chunk** | `190.7 ms` | **`135.7 ms`** | **-29%** |
| **`AsyncRegionLock` contention** | n/a | **`4,270 / 4,270` immediate (`cont=0`)** | **0% contention** |
| **Pipeline errors / `SerialFB`** | n/a | **`err=0`, `SerialFB=0`** | **Zero errors** |

**Controlled Radius-32 Benchmarks** (4,225 chunks, Forge `14.23.5.2864`, Java 8, i5-1145G7 4C/8T, `-Xms2G -Xmx3G`, `view-distance=4`, centered on chunk `(2000, 2000)`):

| Test | Result | Notes |
| :--- | :---: | :--- |
| **Vanilla terrain, no mods** | 107.4 chunks/s | 8,618 chunks in 80.28 s |
| **Stock OTG 9.7 default preset** | 119.3 chunks/s | 4,225 chunks in 35.93 s |
| **Full Flow suite (default OTG preset)** | **140.0 chunks/s** | 30.29 s (**1.17x OTG, 1.30x vanilla**) |
| **Cold DregoraRL (full Flow suite, 12 GB ZGC)** | **80.3 chunks/s** | Stock OTG crashed/deadlocked |
| **Dregora `.mca` validation scan** | **3,109 files / 0 corrupt** | 2,639,510 slots verified |

All **79 / 79** formal `model_check.py` checks and `verify_mixins.py` (**148 mixin classes, 30 configs, 99 SRG refmap entries, 83 OTG-Flow ABI refs**) pass.

---

## 📦 Requirements & Installation

### Requirements
- **Modpack:** `RLCraft Dregora v1.2.0-beta-3.1` (exclusive target)
- **Minecraft:** `1.12.2`
- **Mod Loader:** [Cleanroom](https://github.com/CleanroomMC/Cleanroom) `0.6.x+` (recommended) or [Minecraft Forge](https://files.minecraftforge.net/) `14.23.5.2864+`
- **Core Dependency:** [**MixinBooter**](https://www.curseforge.com/minecraft/mc-mods/mixinbooter) `10.2+` (`11.8+` recommended on plain Forge)
- **Required Companion Mods (all three required):**
  - `worldflow-1.0.5.jar`
  - `chunkflow-1.0.3.jar` ([ChunkFlow](https://www.curseforge.com/minecraft/mc-mods/chunkflow))
  - `OTG-Flow-1.12.2-v9.7.3V.jar` ([OTG-Flow](https://www.curseforge.com/minecraft/mc-mods/openterraingenerator-flow-edition))
- **Java:** Java 8 through Java 25 supported

### Installation
1. Back up your worlds first.
2. Ensure **MixinBooter** is installed in your `mods/` folder.
3. Remove any stock `OpenTerrainGenerator-*.jar` if present.
4. Place **all three JARs** (`worldflow-1.0.5.jar`, `chunkflow-1.0.3.jar`, and `OTG-Flow-1.12.2-v9.7.3V.jar`) into your `mods/` folder.
5. Launch your server or singleplayer game!

---

## 🛠️ In-Game Commands

Execute `/worldflow` in-game for administration and diagnostics:

- `/worldflow noise [stats|toggle|clear]`: Inspect noise counters and toggle branchless gradient evaluation.
- `/worldflow cascade [status|flush|clear|toggle|reload]`: Monitor staged cross-chunk blocks, force a flush, or reload staging state.
- `/worldflow pregen [status|start|stop|toggle|radius <n>|inner <n>|rate <ticks>|reset]`: Configure and monitor gentle background pre-generation.
- `/worldflow pipeline [status|toggle|workers <n>|inflight <n>]`: Inspect or tune parallel generation lanes.
- `/worldflow bench <radius> <workers> <x> <z> [baseThreads]`: Run an automated worldgen benchmark over a chunk square.
- `/worldflow otgstats`: Display live OTG structure caches, BO3/BO4 counts, and staged blocks.
- `/worldflow dumpchunk` / `hashchunk <x> <z> [terrain]`: Dump chunk state or compute canonical SHA-256 hash.
- `/worldflow diffarea` / `unloadarea <cx> <cz> <radius>`: Compare or unload test generation areas.
- `/worldflow probe`: Run runtime compatibility and generator probe checks.

---

## ⚙️ Configuration Summary (`config/worldflow.cfg`)

- **`Enable Parallel Generation`** (Default: `true`): Master toggle for the multi-threaded generation pipeline.
- **`Parallel Worker Threads`** (Default: `0`): Worker count (`0` = auto: CPU quota when idle/bench, `cores - 1` when players online).
- **`Max In-Flight Generations`** (Default: `96`): Max concurrent chunks across pipeline stages (`8` to `512`).
- **`Enable Async Region Locking`** (Default: `true`): Non-blocking asymmetric RW `AsyncRegionLock`.
- **`Decouple Light Stage`** (Default: `true`): Release `FEATURES` locks at `FEATURES_DONE` and run `LIGHT` in parallel.
- **`Enable Async Chunk Send`** (Default: `true`): Off-thread `SPacketChunkData` encoding via `AsyncChunkPacketBuilder`.
- **`Enable Initial Radial Spawn`** (Default: `true`): Radial spawn-burst starting from the player's chunk (`Initial Radial Spawn Radius=6`).
- **`Enable Biome Prefetcher`** (Default: `false`): Optional async OTG biome warm-up ahead of wavefront.
- **`Enable Trace Logging`** (Default: `false`): Writes trace/fingerprint/stall logs when enabled for diagnostics.
- **`enableCascadeFix`** (Default: `true`): Enables cross-chunk block staging (`stageOTGBlocks=true`, `stageForgeDecorators=true`).
- **`Branchless Gradients`** (Default: `true`): Enables vectorized bit-identical Perlin noise math.

---

## ❓ Frequently Asked Questions (FAQ)

**Q: Does WorldFlow change how my world looks?**
**A:** No. WorldFlow's vectorized noise engine is **100% bit-identical** to vanilla, and `CanonicalOrder` preserves deterministic cross-chunk convergence.

**Q: What is the difference between WorldFlow, ChunkFlow, and OTG-Flow?**
**A:**
- **WorldFlow** handles parallel chunk generation, lighting, cascade staging, packet encoding, and third-party worldgen mod optimizations.
- **ChunkFlow** handles lock-free `.mca` disk reads, batched header flushes, async NBT saves, pooled zlib, and directional streaming.
- **OTG-Flow** is the concurrency-hardened OpenTerrainGenerator fork required by DregoraRL.
All three must be installed together.

**Q: Have the old Nether, Aether, Underneath, and Lost Cities bugs been fixed?**
**A:** Yes. All previously reported corruption issues across Overworld, Nether, The End, Lost Cities, The Aether, and The Underneath are resolved in this release, though you should still keep world backups and treat the stack as experimental.

**Q: Is WorldFlow compatible with Chunk-Pregenerator?**
**A:** Yes. Chunk-Pregenerator benefits from WorldFlow's parallel pipeline, vectorized noise, and cascade freeze prevention.

**Q: Can I use WorldFlow in my modpack or fork it?**
**A:** Yes. WorldFlow is licensed under **GPL-3.0**. Note that it is made exclusively for `RLCraft Dregora v1.2.0-beta-3.1` and is on indefinite hiatus, so you are welcome to fork and continue development.

---

## 🔗 Links & Community

- **Source Code & Archive:** [GitHub](https://github.com/Brilliafy/WorldFlow)
- **Required Companion Mods:** [ChunkFlow](https://www.curseforge.com/minecraft/mc-mods/chunkflow) (Lock-Free Disk I/O) | [OTG-Flow](https://www.curseforge.com/minecraft/mc-mods/openterraingenerator-flow-edition) (Concurrent OTG World Engine)
