> [!WARNING]
> ### HARD MUTUAL DEPENDENCY, EXCLUSIVE TARGET & EXPERIMENTAL DISCLAIMER
> **Project status: indefinite hiatus** (no longer actively maintained, though all previously reported chunk/dimension corruption issues are resolved and performance is solid).
>
> **All three Flow mods MUST be installed together — removing any one prevents startup.**
> - **[WorldFlow](https://github.com/Brilliafy/WorldFlow)** (`worldflow`) **REQUIRES** both **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** (`openterraingenerator`) and **[ChunkFlow](https://github.com/Brilliafy/ChunkFlow)** (`chunkflow`).
> - **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** and **[ChunkFlow](https://github.com/Brilliafy/ChunkFlow)** both **REQUIRE** **WorldFlow** (and stock `OpenTerrainGenerator 9.7` is rejected at startup).
> - **Enforced in JAR:** Forge loads them in an acyclic DAG (`openterraingenerator` -> `chunkflow` -> `worldflow`) via `required-after`, and runtime `FMLPreInitializationEvent` checks fail cleanly via `MissingModsException` if any companion is missing.
>
> **Made EXCLUSIVELY for `RLCraft Dregora v1.2.0-beta-3.1`.**
>
> **ALWAYS BACK UP YOUR WORLDS before installing or updating.** Tested across **Overworld, Nether, The End, Lost Cities, The Aether, and The Underneath**, but still **should be considered experimental**.

<div align="center">

<table style="display: inline-table; border: 1px solid #3b82f6; border-radius: 8px; background-color: rgba(59, 130, 246, 0.08); padding: 8px 16px; margin: 12px auto;">
  <tr>
    <td style="vertical-align: middle; padding-right: 12px;">
      <a href="https://github.com/Brilliafy/ChunkFlow">
        <img src="https://raw.githubusercontent.com/Brilliafy/ChunkFlow/main/logo.png" width="36" height="36" alt="ChunkFlow Logo" style="border-radius: 6px; vertical-align: middle;" />
      </a>
    </td>
    <td style="vertical-align: middle; text-align: left; font-size: 14px;">
      <b>Pair with <a href="https://github.com/Brilliafy/ChunkFlow">ChunkFlow</a> and <a href="https://github.com/Brilliafy/OTG-Flow">OTG-Flow</a></b> for end-to-end parallel chunk generation, lock-free region I/O, and zero-stall exploration.
    </td>
  </tr>
</table>

<br />

<img src="logo.png" alt="WorldFlow Logo" width="128" height="128" />

# WorldFlow

**Deterministic Parallel World Generation, Starlight-Style Lighting, Cascade Elimination & Deep Mod Optimization for Minecraft 1.12.2**

[![Minecraft](https://img.shields.io/badge/Minecraft-1.12.2-blue.svg?style=flat-square&logo=minecraft)](https://minecraft.net/)
[![Platform](https://img.shields.io/badge/Platform-Cleanroom%20%7C%20Forge-orange.svg?style=flat-square)](https://github.com/CleanroomMC)
[![Version](https://img.shields.io/badge/Release-v1.0.4-brightgreen.svg?style=flat-square)](https://github.com/Brilliafy/WorldFlow/releases)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue.svg?style=flat-square)](LICENSE)
[![MixinBooter](https://img.shields.io/badge/Requires-MixinBooter%2010.2+-purple.svg?style=flat-square)](https://www.curseforge.com/minecraft/mc-mods/mixinbooter)
[![ModelChecks](https://img.shields.io/badge/Formal%20Checks-79%20%2F%2079%20Pass-success.svg?style=flat-square)](#verification-and-diagnostics)

</div>

WorldFlow is a ground-up parallel world-generation engine for Minecraft 1.12.2 on Cleanroom and Forge. It moves terrain generation, carving, feature decoration, cross-chunk lighting, and chunk packet encoding off the server tick thread while preserving deterministic, single-threaded-equivalent results without cascading freezes, deadlocks, or thread-safety corruption.

All previously reported generation, tree, lighting, and dimension-transition corruption issues are fully resolved. WorldFlow has been verified across **Overworld, Nether, The End, The Aether, The Underneath, and Lost Cities** with zero errors, zero lock contention in steady-state `AsyncRegionLock` runs, and zero serial fallbacks. It ships alongside [ChunkFlow](https://github.com/Brilliafy/ChunkFlow) (lock-free region I/O and async NBT saving) and [OTG-Flow](https://github.com/Brilliafy/OTG-Flow) (concurrency-hardened OpenTerrainGenerator).

## Pipeline Architecture

```mermaid
flowchart TD
    REQ["Chunk Request (Player Cone + Distance Score)"] --> BASE["Tier 2: baseLane (Terrain & NoiseGen Vectorized)"]
    BASE --> CARV["Carvers (Vanilla / BetterCaves / Quicksoil / DimStack)"]
    CARV --> FEAT["Tier 3: FEATURES Shards (AsyncRegionLock Exclusive r=1/2)"]
    FEAT -->|"Cross-chunk writes"| CRDT["ProtoChunk 3x3 RYOW + LWW CRDT / CascadeBlockBuffer"]
    FEAT --> FD["FEATURES_DONE (Release Lock Immediately)"]
    FD -->|"3x3 FULL neighbors ready"| LIGHT["Tier 1: lightLane (RW Light Lock: Distance-2 Parallel)"]
    LIGHT --> FLP["FlatLightPropagator + LightDeltaBuffer"]
    FLP --> PKT["AsyncChunkPacketBuilder (Off-Thread SPacketChunkData)"]
    PKT --> PUB["PublishManager (Global 16 pkt/tick Budget) -> FULL"]
```

Unlike naive thread pools that serialize entire regions or risk torn cross-chunk writes, WorldFlow decouples every stage cleanly. Workers drain **three priority lanes** (`lightLane` first, `baseLane` second, `FEATURES` shard queues third) using lock-free `ConcurrentLinkedQueue`s and `LockSupport.parkNanos` (no global monitor wake contention). Shard count scales automatically from 1 to 16 based on worker count.

`AsyncRegionLock` uses asymmetric non-blocking read/write ownership with FIFO writer fairness. `FEATURES` acquires exclusive ownership over its lock radius, while decoupled `LIGHT` acquires `WRITE` on the center chunk and `READ` on its neighbors so `LIGHT` passes at Chebyshev distance 2 run in parallel (2.25x to 6.25x denser than exclusive locking). Priority-ordered `deferredRegionLocks` use center-only reservations (`reservedCenters`) rather than partial-slot waits, preventing both starvation and partial-lock deadlocks.

## Verified Six-Dimension Support

| Dimension | Generator / Mod Stack | Status and Key Fixes |
| :--- | :--- | :--- |
| **Overworld** | Vanilla, `OTG-Flow`, `DregoraRL`, `Biomes O' Plenty` | Verified corruption-free. Full parallel terrain, BO3/BO4 plotting, canonical RNG, seamless cross-chunk lighting, and fast dimension return via `TeleporterMixin`. |
| **Nether** | Vanilla Hell, `BetterNether`, `VerticallyStackedDimensions` (DimStack) | Verified corruption-free. `TransitionGen` `ThreadLocal<ChunkPrimer>`, `NoiseField` per-thread buffers, parallelized `BetterNether` Worley/stencil pipeline, `WorldGenHellLava` unloaded guard, and zero main-thread supersedes. |
| **The End** | Vanilla End, `DragonFightManager` | Verified corruption-free. Async `DragonFightManagerMixin` redirects `loadChunks`, `hasDragonBeenKilled`, and `findExitPortal` to eliminate synchronous End-entry supersedes; seamless End lamp and island cross-chunk lighting. |
| **The Aether** | `aether_legacy`, `DynamicTrees Aether` | Verified corruption-free. Isolated `ChunkProviderAether`, thread-safe entity staging, `MapGenQuicksoil` hoisted block check, `AetherGenFoilage` guards, and `ProtoChunk` published `3x3` RYOW fixing bare/thin DynamicTrees Skyroot skeletons. |
| **The Underneath** | `Underneath`, `YungsLaw`, `SRParasites` | Verified corruption-free. `YungsLaw` exact 3-pass separable `O(N)` dilation, `RYOW` 16-bit vertical section mask fixing missing blocks/RMW gaps, fast unloaded-staging filtering, and `SRP` entity/data optimizations. |
| **Lost Cities** | `LostCities` | Verified corruption-free. Thread-safe `ConcurrentHashMap` static caches across `BuildingInfo`, `BiomeInfo`, `CitySphere`, `Highway`, `Railway`, `City`, and `WorldTypeTools`, plus bounded LRU `cachedPrimers` (512) and `cachedHeightmaps` (2,048). |

`WorkerGeneratorContext` also isolates `ChunkGeneratorWasteland` (NuclearCraft) and `ChunkGeneratorVoid` (DimStack) alongside every dimension above.

## Core Engine Systems

**Canonical determinism and lock-free cross-chunk convergence.** `CanonicalOrder` defines an approach-direction-invariant `(cx, cz)` total order and `(rank, seq)` last-write-wins comparator. During `FEATURES`, writes into loaded `3x3` `ProtoChunk` neighbors go through a lazy sparse LWW conflict resolver (`setCrossChunkBlockState`), while writes into unloaded chunks enter `CascadeBlockBuffer` (compact primitive-array `BlockQueue`, ~40 bytes/block with tail coalescing, lazy TileEntity NBT map, canonical TE pairing, canonical entity and tick flush ordering, and persistence to `cascade_staging.dat`). `StructureNbtStager` stages NBT/structure writes losslessly with adaptive drain budgets.

**Read-your-own-writes (RYOW) 16-bit vertical section masking.** `ThreadLocalWorldView` pairs a thread-local staged overlay with a published `3x3` `ProtoChunk` stencil and a `Long2IntOpenHashMap` 16-bit vertical section mask. Generators such as DynamicTrees and YungsLaw see exact prior writes across chunk borders without touching live chunks, while clean vertical sections skip overlay lookups in `O(1)`.

**Starlight-style lighting and seamless client sync.** `FlatLightPropagator` replaces slow `BlockPos`-heavy vanilla BFS with primitive `int[]` queues (20-bit packed `(rx, y, rz)`), a `3x3` `ExtendedBlockStorage` cache, an `int[9]` empty-section bitmap fast-skip, darkening and brightening BFS with a `16,384` node budget, and dirty section masks. `LightDeltaBuffer` packs off-center deltas during parallel `LIGHT` passes and drains them atomically into `PublishManager`'s coalesced light resend queue, preserving `oldLevel` for accurate darkening and eliminating chunk-border lighting seams.

**Global packet budgeting and async network encoding.** `AsyncChunkPacketBuilder` pre-encodes vanilla-wire-compatible `SPacketChunkData` off-thread after `LIGHT`. `PublishManager` enforces a global `NORMAL_MAX_TOTAL_PACKETS_PER_TICK = 16` budget across publish, light resends, and full-chunk resends (leaving quiesce and save paths uncapped) while precomputing player chunk distances in `O(N * players)` before sorting and throttling `tileEntityHygiene()` to every 5 ticks.

**Player-first scheduling and fast dimension switching.** `StatusHolder` sorts by `priorityScore` descending (player distance plus forward movement cone) before `fullOrder`, re-scoring when players move more than 2 chunks and canceling stale unstarted requests outside `viewDistance + 6`. `TeleporterMixin` performs bounded portal searches with zero synchronous chunk generations and queues landing rings asynchronously. `PlayerChunkMapEntryMixin` checks `inFlight`/`pending` before touching disk (cutting ~98% of redundant `isChunkGeneratedAt()` calls) and enforces an 8 ms/tick synchronous `loadChunk()` budget so disk bursts cannot starve worker halo tasks.

**ZGC-aware memory budget and vectorized noise.** `MemoryBudget` tracks GC pause time via an EMA that excludes concurrent ZGC cycles (`ZGC Cycles` bean) from STW pause ratios and guarantees a `minProgressFloor()` so idle pools never stall under backpressure. `NoiseGeneratorImprovedMixin` replaces scalar Perlin loops with branchless gradient evaluations that remain 100% bit-identical to vanilla.

**Zero-overhead vanilla supersede guards and gentle pregen.** Mixins on `BlockDynamicLiquid`, `BlockLiquid`, `BlockStaticLiquid`, `BlockFalling`, `BlockFarmland`, `BlockFluidBase`, `BlockFluidClassic`, `Chunk.enqueueRelightChecks`, `WorldGenHellLava`, `WorldGenBigTree`, `DragonFightManager`, `MapStorage`, and `WorldEntitySpawner` prevent stray unloaded-neighbor lookups from stalling or superseding in-flight parallel chunks. A gentle background `PregeneratorEngine` also fills rings between `innerRadiusChunks` (12) and `radiusChunks` (32) only when players are idle and server tick time stays below 45 ms.

**Diagnostics and release cleanliness.** `SilentErrorTracker` counts every caught error per site while capping stack traces at 3. `DeadlockAndStallDetector` runs `ThreadMXBean` checks on 30-second intervals and 5-second stalls, dumping targeted stacks and active worker task ages to `stalls.log`. `ModVerificationReport` summarizes lanes, lock metrics, and silent error counts. All trace, fingerprint, and slow-path logs default to `false` in release builds for maximum throughput and clean logs.

## Complete Supported Mods and Optimizations Matrix

WorldFlow registers **30 Mixin configs totaling 148 mixin classes** (99 SRG refmap entries, 83 OTG-Flow ABI refs). Every third-party integration is conditionally loaded via `Loader.isModLoaded` so absent mods carry zero overhead.

| Mod / Integration | Mixin Config | Key Thread-Safety & Performance Optimizations |
| :--- | :--- | :--- |
| **OpenTerrainGenerator (`OTG-Flow`) & DregoraRL** | `mixins.worldflow.otg.json` | Concurrent per-worker terrain gen, `ForgeWorldHeightMixin` direct `getLoadedChunk` checks and single `ThreadLocal` lookup, `ForgeWorldNullGuardMixin`, `SmoothingAreaNullGuardMixin`, `ObjectSpawnerMixin`, `OTGEngineEventMixin`, `BiomePrefetcher`, `BO4PlanLookahead`, and decoupled `spawnPlotMonitor` prewarm. |
| **BetterNether** | `mixins.worldflow.betternether.json` | Stamp-invalidated 16,384-slot biome cache, RYOW-safe `2x2` `ExtendedBlockStorage` stencil eliminating ~150k to 250k+ `BlockPos` allocs/chunk, `CityStructureManager` `O(n^2)` precomputed `noiseX` tables (~100x to 150x fewer Worley evals), `PermutationTable` `double[512]` LUT, `WorleyNoiseID3D`/`WorleyNoise` squared-distance early exits (99 fewer `Math.sqrt` per distorted sample), `BigStructure` empty-`StructureChunk` leak fix + Y-band skip, `StructureManager` `O(S)` compaction fix, and `ThreadLocal<double[]>` feature noise. |
| **DynamicTrees (+ BOP / DefiledLands / Quark / Aether / Traverse)** | `mixins.worldflow.dynamictrees.json` | Cross-worker immutable `PoissonDiscChunkSet` cache (eliminates up to 8x duplicate neighbor solves), `BlockBranch.destroyMode` thread-local isolation, thickness-upgrade winning over stale lower-rank leaves/branches, `SimpleBitmap` zero-alloc bitwise ops, `NodeInflator` & `BiomeRadius` `MutableBlockPos` reuse, `SimpleVoxmap` precomputed `layerSize`, cached `EnumFacing.values()`, `WorldGeneratorTrees` flat-world fast path + reused ground finder, deferred `DtForensics` string encoding. |
| **BetterCaves** | `mixins.worldflow.bettercaves.json` | Fixes `WaterRegionController` shared-`Random` race (`ThreadLocal<Random>`), zero-alloc flat `double[]` cube buffers replacing `NoiseCube`/`NoiseColumn`/`Vector3f` churn, eliminates 256/chunk `HashMap<Integer, Float>` threshold maps, caches `BiomeDictionary.hasType(OCEAN)`, and adds lazy `wf$getFastNoiseGen()` fallback for NoiseThreader compatibility. |
| **BetterMineshafts** | `mixins.worldflow.bettermineshafts.json` | `O(1)` cached `Biome -> MineshaftVariantSettings` and OCEAN/BEACH caches, `@Redirect` on `BiomeDictionary.hasType` for FermiumMixins compatibility, `MutableBlockPos` and cached `IBlockState` constants in `MineshaftPiece`, plus upstream `addVines` E/W `getXOffset()` bugfix. |
| **YungsLaw** | `mixins.worldflow.yungslaw.json` | Exact 3-pass separable `O(N)` sliding-window dilation (`Y -> Z -> X`) replacing 6-nested `O(r^3)` loops, `ReferenceOpenHashSet` block classification with `Blocks.AIR` short-circuit and 1-entry cache, thread-local dilation buffers, and redundant non-center `setBlockState` skipping. |
| **Lost Cities** | `mixins.worldflow.lostcities.json` | `ConcurrentHashMap` caches for `BuildingInfo`, `BiomeInfo`, `CitySphere`, `Highway`, `Railway`, `City`, and `WorldTypeTools`; cached sorted biome registry list in `CitySphere`; bounded thread-safe LRU caches in `LostCityChunkGenerator` (512 primers / 2,048 heightmaps). |
| **The Aether (`aether_legacy`)** | `mixins.worldflow.aether.json` | Thread-safe isolated `ChunkProviderAether`, worker entity-spawn staging fixing `loadedEntityList` CME, `MapGenQuicksoil` hoisted `topBlock` check, `AetherGenFoilage` and `BlockAetherGrass` concurrency guards. |
| **VerticallyStackedDimensions (DimStack)** | `mixins.worldflow.dimstack.json` | `TransitionGen` `ThreadLocal<ChunkPrimer>`, `NoiseField` per-thread `IdentityHashMap<Object, double[][]>`, `NetherTop` isolation, `PortalGen` 16-entry `IBlockState[16]` LUT with hoisted `ExtendedBlockStorage` refs. |
| **Quark** | `mixins.worldflow.quark.json` | Integer sphere bounding-box clipping and `dx^2+dy^2+dz^2 < r^2` before RYOW `2x2` `ExtendedBlockStorage` reads across Basalt/Marble/Limestone/Jasper/Slate, `MutableBlockPos` vertical scans, cached enum arrays, and `ThreadLocal<Random>` in `QuarkMultiChunkFeatureGenerator`. |
| **Recurrent Complex** | `mixins.worldflow.reccomplex.json` + `compat` | `MazePool` isolation, `RCWorldgenMonitor` hooks, and `RCSavedDataMixin` replacing `O(entries * chunks)` `removeIf` scans with direct `O(entryChunks)` rasterized removals. ABI-verified against `1.4.8.6` and `1.4.8.7`. |
| **RLTweaker** | `mixins.worldflow.rltweaker.json` | `RCHandlerMixin` inlines `dx*dx + dz*dz` replacing two `new double[2]` allocations and reflective `distanceSq(...)`. |
| **Doomlike Dungeons** | `mixins.worldflow.doomlike.json` | Hoisted dimension/spawn checks outside ~169-chunk neighbor scan, inline 48-bit LCG replacing `new Random()`, lazy `dungeonLocs`, skips `Builder.buildDungeonsChunk` when empty. ABI-verified against `1.14.12` and `1.14.17`. |
| **Roguelike Dungeons (Fnar)** | `mixins.worldflow.json` (`compat`) | Fast `WorldEditor1_12.setBlock` (1 `BlockPos`, 1 `getBlockState`, cached identity `Set<Block>`), `FastRectSolidIterator` primitive cursor, deterministic `Math.random()` routing across 5 conditional mixins (`DyeColor`, `Wood`, `DesignPattern`, `PlatformsRoom`, `BuiltinThemeSettings`), and TileEntity chest loot preservation. |
| **BattleTowers** | `mixins.worldflow.battletowers.json` | Per-world `ReentrantLock` in `WeakHashMap` (replaces reflective `wait(10L)` polling), `Biome`/`Class<?>` keyed caches, `ExtendedBlockStorage` surface scans, overflow-safe `long distSq` early reject. |
| **Ice and Fire** | `mixins.worldflow.iceandfire.json` | Cached `WorldGenMinable[4]` arrays for copper/silver, cached `STONE` `BlockMatcher`, `ExtendedBlockStorage` `getNetherHeight()`, and thread-safe `MyrmexWorldData`. |
| **Lycanites Mobs** | `mixins.worldflow.lycanites.json` | `O(1)` amortized `16x16`-chunk spatial bucket index replacing `O(D)` full-map dungeon scans, fluid guards, and `LycanitesSpawnLocation` supersede protection. |
| **Biomes O' Plenty** | `mixins.worldflow.json` (`compat`) | Missing-variant guards on `BlockBOPGrass` and `BlockBOPPlant` for safe parallel execution. |
| **CoralReef** | `mixins.worldflow.coralreef.json` | Fixes shared mutable `double[] noise` race via `ThreadLocal<double[]>`, caches lowercased biome names, skips `getTop` in disallowed biomes (RNG-identical), and uses `2x2` `ExtendedBlockStorage` scans. |
| **IllagersPlus** | `mixins.worldflow.illagers.json` | Checks dimension, flat world, and exact biome class once per chunk before dispatch; `ExtendedBlockStorage` generation height scan. |
| **Arachnid** | `mixins.worldflow.arachnid.json` | Reused `MutableBlockPos` across 3D log/liquid scans, `carveDisc`, `touchesWall`, and surface checks in `CaveWebsFeature` and `BurrowFeature`. |
| **NuclearCraft** | `mixins.worldflow.nc.json` | Zero-alloc primitive `int[]` scan in `OreGeneratorMixin` and thread-safe `RadiationHelperMixin`. ABI-verified against `2.19a` and `2.19d`. |
| **Charm** | `mixins.worldflow.charm.json` | Secondary `dim -> villageSeed -> Set<ChunkPos>` index turning `O(allVillageChunks)` scans into `O(villageSize)`. |
| **SnowRealMagic** | `mixins.worldflow.snow.json` | Skips non-skylight dimensions (Nether/End) and all-warm chunks; RYOW `2x2` `ExtendedBlockStorage` cache, `MutableBlockPos`, water-only freeze check, temp-before-light check. |
| **SRParasites** | `mixins.worldflow.srp.json` | Replaces per-attempt `new Random()` with `worldServerIn.rand`, uses `getHeightValue(lx, lz)`, filters chunks before `ChunkPos` alloc, primitive `int[]` mirrors in `SRPWorldData`, and fixes forward-loop `removeNode` skip bug in `checkHeartExistance`. |
| **SereneSeasons** | `mixins.worldflow.sereneseasons.json` | Hoists season melt chance outside chunk loop, reuses `MutableBlockPos`, uses SRG-mapped `WorldLcgAccessor` (`field_73005_l`) and `BlockIceInvoker` (`func_185679_b`). |
| **Alfheim** | `mixins.worldflow.alfheim.json` | Per-thread `AlfheimThreadLocalLight`, `5x5` `WorldChunkSlice` filling from `ProtoChunk`, non-center write routing into `LightDeltaBuffer`, and packet light-flush skip when pre-lit. |
| **NoiseThreader** | `mixins.worldflow.noisethreader.json` | Zero-config `NoiseThreaderGuard` and handler mixins preventing duplicate threading conflicts with OTG and vanilla generators. |
| **UniversalTweaks** | `mixins.worldflow.universaltweaks.json` | `UTTidyChunkMixin` compatibility guard during parallel publish. |
| **FancyMenu (Client)** | `mixins.worldflow.fancymenu.json` | Fixes title-screen file-descriptor leak (`EMFILE` / `SIGABRT exitcode 6`) under ZGC by closing `IResource` and `ImageIO` streams in `AdvancedAnimation` and `ResourcePackAnimationRenderer`. |

## Verification and Diagnostics

Every release passes both automated verification harnesses before deployment. `docs/multithreading/model_check.py` passes **79 / 79** formal and property-based checks covering phase-DAG acyclicity, `FEATURES_DONE -> 3x3 -> LIGHT -> FULL` liveness, asymmetric RW `AsyncRegionLock`, LWW CRDT cross-chunk convergence, canonical light delta merges, BO4 1024-stripe deadlock freedom, `YungsLaw` separable dilation bit-parity, `RYOW` 16-bit section mask recall, global packet budgeting, `CascadeBlockBuffer` batched TE ops, `WorldFlowEntityList` coalescing, `OreGen` stamped height cache, `ChunkFlow` buffer/zlib invariants, `PublishManager` precomputed sort parity, radial spawn-burst monotonicity (`r <= 16`), priority-ordered `lightLane`/`baseLane` preemption, per-dimension deferred lock isolation, and `parkedFeaturesDoneSet`/`publishableSet` parity. `tools/verify_mixins.py` passes across **148 mixin classes in 30 configs**, checking all **99 SRG refmap entries** and **83 OTG-Flow ABI references**.

Latest scheduler upgrades also include `SpawnBurstCoordinator` (initial radial spawn-burst starting strictly at player chunk `ring 0` and expanding outward to `min(viewDistance, 6)` with 15s timeout fallback), priority-ordered `lightLane`/`baseLane` with `LongAdder` counters, per-dimension deferred lock queues with `ThreadLocal` scratch buffers, `O(worlds * players)` priority refresh, O(1) `inPublishQueue` guard, and same-tick admission refill after publishing.

## Measured Benchmarks

**Pass 5 live DregoraRL multi-dimension trace** (`worldflow-trace-20261226-110459` baseline vs Pass 5 `latest.log`, Cleanroom, Java 25, ZGC, 8 GB heap, `WorldFlow 1.0.3` + `ChunkFlow 1.0.1` + `OTG-Flow v9.7.1V`):

| Metric | Prior Baseline | Pass 5 Latest | Change |
| :--- | :---: | :---: | :---: |
| **`BO4Plot` lock wait total / max** | `257,966 ms` / `13,085.2 ms` | `74,152 ms` / `3,924.4 ms` | **-71% / -70%** |
| **`BO4Plot` lock hold total / max** | `60,916 ms` / `12,810.8 ms` | `25,268 ms` / `3,702.8 ms` | **-59% / -71%** |
| **`CustomObjectCollection` load total** | `173,196 ms` | `82,583 ms` | **-52%** |
| **`TreeGen` total time** | `64,727 ms` | `28,276 ms` | **-56%** |
| **`CustomObjectGen` total time** | `82,636 ms` | `16,916 ms` | **-80%** |
| **Average `doPop` per chunk** | `190.7 ms` | `135.7 ms` | **-29%** |
| **`AsyncRegionLock` immediate / contended** | n/a | `4,270 / 4,270` (`cont=0`) | **0% contention** |
| **Pipeline errors / `SerialFB`** | n/a | `err=0`, `SerialFB=0` | **Zero errors** |
| **`DiskChk` avg latency** | n/a | `0.003 ms` (`n=6,895`) | **~98% avoided** |
| **`AsyncChunkPacketBuilder` avg / fail** | n/a | `0.11 ms` (`6,654` built, `fail=0`) | **Off-thread** |

**Controlled Radius-32 benchmarks** (Forge `14.23.5.2864`, Java 8, i5-1145G7 4C/8T, `-Xms2G -Xmx3G`, `view-distance=4`, 4,225 chunks around `(2000, 2000)`):

| Test | Chunks | Time & Rate | Errors |
| :--- | :---: | :---: | :---: |
| **Vanilla terrain, no mods** | 8,618 | 80.28 s = **107.4 chunks/s** | 0 |
| **Stock OTG 9.7 default preset, no optimization mods** | 4,225 | 35.93 s = **119.3 chunks/s** | 0 |
| **OTG-Flow + WorldFlow 1.0.3 + ChunkFlow 1.0.1** | 4,225 | 30.29 s = **140.0 chunks/s** (1.17x OTG, 1.30x vanilla) | 0 |
| **DregoraRL cold preset (full Flow trinity, 12 GB ZGC)** | 4,225 | **80.3 chunks/s** (stock OTG crashed/deadlocked) | 0 |
| **Real Dregora backup `.mca` scan** | 2,639,510 slots | 3,109 `.mca` files validated | 0 corrupt |

## Installation

Install Minecraft `1.12.2` with Cleanroom `0.6.x+` (recommended) or Forge `14.23.5.2864+`, plus MixinBooter (`10.2+`, `11.8+` on plain Forge). **Install all three required jars together** (removing any stock `OpenTerrainGenerator-*.jar`):
- `worldflow-1.0.4.jar`
- `chunkflow-1.0.2.jar` ([ChunkFlow](https://github.com/Brilliafy/ChunkFlow))
- `OTG-Flow-1.12.2-v9.7.2V.jar` ([OTG-Flow](https://github.com/Brilliafy/OTG-Flow))

WorldFlow is primarily server-side (clients do not need it to join dedicated servers, though installing it on clients powers singleplayer and includes the optional FancyMenu FD-leak fix).

## Commands (`/worldflow`)

| Command | Usage | Description |
| :--- | :--- | :--- |
| `/worldflow noise` | `stats \| toggle \| clear` | Inspect noise counters and toggle branchless gradient evaluation |
| `/worldflow cascade` | `status \| flush \| clear \| toggle \| reload` | Monitor staged cross-chunk blocks, force a flush, or reload staging state |
| `/worldflow pregen` | `status \| start \| stop \| toggle \| radius <n> \| inner <n> \| rate <ticks> \| reset` | Control gentle background ring pre-generation |
| `/worldflow pipeline` | `status \| toggle \| workers <n> \| inflight <n>` | Inspect or dynamically tune parallel generation lanes |
| `/worldflow bench` | `<radius> <workers> <x> <z> [baseThreads]` | Run an automated worldgen benchmark over a chunk square |
| `/worldflow otgstats` | (no args) | Display OTG structure cache regions, BO3/BO4 counts, and staged blocks |
| `/worldflow dumpchunk` / `hashchunk` | `<x> <z> [terrain]` | Dump chunk state or compute canonical SHA-256 hash for determinism audits |
| `/worldflow diffarea` / `unloadarea` | `<cx> <cz> <radius>` | Compare or unload pregenerated test areas |
| `/worldflow probe` | (no args) | Run runtime compatibility and generator probe checks |

## Configuration Reference (`config/worldflow.cfg`)

Defaults below match `ModConfig.java` directly:

| Section | Key | Default | Notes |
| :--- | :--- | :---: | :--- |
| **Concurrency** | `Enable Parallel Generation` | `true` | Master toggle for the multi-threaded generation pipeline |
| **Concurrency** | `Parallel Worker Threads` | `0` | `0` = auto (CPU quota when idle/bench, `cores - 1` when players online) |
| **Concurrency** | `Max In-Flight Generations` | `96` | Max concurrent chunks across pipeline stages (`8` to `512`) |
| **Concurrency** | `Enable Async Region Locking` | `true` | Non-blocking asymmetric RW `AsyncRegionLock` |
| **Concurrency** | `Feature/Light Lock Radius` | `1` | `1` = `3x3` max parallelism; `2` = `5x5` atomic overhang lighting |
| **Concurrency** | `Decouple Light Stage` | `true` | Release `FEATURES` locks at `FEATURES_DONE` and run `LIGHT` in parallel |
| **Concurrency** | `Enable Async Chunk Send` | `true` | Off-thread `SPacketChunkData` encoding via `AsyncChunkPacketBuilder` |
| **Concurrency** | `Enable ThreadLocal Isolation` | `true` | `ThreadLocalWorldView` isolation barrier |
| **Concurrency** | `Enable Concurrent OTG Terrain` | `true` | Per-worker `ChunkProviderOTG` terrain generation |
| **Concurrency** | `Enable Biome Prefetcher` | `false` | Optional async OTG biome warm-up ahead of wavefront |
| **Concurrency** | `Deterministic Coordinate RNG` | `true` | Seeds `World.rand` and `Math.random()` shims from `(worldSeed, cx, cz)` |
| **Concurrency** | `Force Instant Falling During Generation` | `true` | Resolves sand/gravel instantly off-thread |
| **Concurrency** | `Serialize Unknown Generators` | `true` | Routes unaudited `IWorldGenerator` mods to `WorldFlow-Serial-0` |
| **Concurrency** | `Skip Publish Lighting` | `false` | Fast-pregen toggle skipping publish lighting |
| **Concurrency** | `Enable Runtime Assertions` | `false` | Enables `WF-ASSERT-*` checks for verification runs |
| **Concurrency** | `Enable Trace Logging` / `Trace Chunk Fingerprints` | `false` / `false` | Writes `trace.tsv`/`fingerprints.tsv`/`stalls.log` when enabled |
| **Cascade Fix** | `enableCascadeFix` | `true` | Master toggle for cross-chunk cascade staging |
| **Cascade Fix** | `stageOTGBlocks` / `stageForgeDecorators` | `true` / `true` | Stage OTG/Dregora and general Forge cross-chunk writes |
| **Cascade Fix** | `maxStagedBlocksPerChunk` | `16384` | Per-chunk cap (`256` to `65536`) |
| **Cascade Fix** | `persistStagedBlocks` | `true` | Saves staged blocks to `world/data/cascade_staging.dat` |
| **Noise** | `Enable Mod` / `Branchless Gradients` | `true` / `true` | Vectorized bit-identical Perlin noise |
| **Pregenerator** | `Enable Mod` | `true` | Gentle background pre-generation |
| **Pregenerator** | `Radius` / `Inner Radius` | `32` / `12` | Outer and untouched dead-zone chunk radii |
| **Pregenerator** | `Interval` / `Max Tick Time (ms)` | `40` / `45.0` | Ticks between chunks and tick-budget backoff threshold |
| **Pregenerator** | `Only When Players Settled` / `Overworld Only` | `true` / `true` | Idle player requirement and dimension-0 restriction |

## Building from Source

Build with JDK 25 (or 17/21); Gradle compiles Java 8 bytecode automatically:

```bash
git clone https://github.com/Brilliafy/WorldFlow.git
cd WorldFlow
./gradlew build --no-daemon
```

Output jar: `build/libs/worldflow-1.0.4.jar`.

## License and Credits

Developed by Brilliafy under the [GNU General Public License v3.0 (GPL-3.0)](LICENSE). Cascade staging concept inspired by Luke100000. See [CONTRIBUTING.md](CONTRIBUTING.md) and [CHANGELOG.md](CHANGELOG.md) for guidelines and history.
