# WorldFlow Changelog

## v1.0.5 - Empty Chest/Spawner Fix & High-Core-Count Concurrency Hardening (2027-01-01)

### Fixed
- **Empty Chests, Droppers, Attached Inventories & Default `minecraft:pig` Spawners**:
  - `CascadeBlockBuffer`: prefer live non-invalid `TileEntity` instances over staged NBT during flush, defer `teMap.remove(posLong)` until the final staged entry per position (`lastIndexByPos`) so earlier non-TE block writes never invalidate a later chest/spawner, and create missing TEs on the main-thread `stageBlock` fast path when explicit NBT is present.
  - `ProtoChunk`: stop snapshotting blank default TE NBT in `stageBlockWrite` (pass `explicitTeNbt` directly), and apply explicit `teNbt` in `applyBlockWrite` even when `Chunk.setBlockState` returns `null` (`oldState == state`).
  - `ThreadLocalWorldView`: pass `null` NBT instead of blank TE snapshots in staged `setBlockState` branches, check `CascadeBlockBuffer.getStagedTileEntity` first in `getTileEntity` for published `ProtoChunk` and `PublishedChunkMirror`, and call `stageTileEntity` in the unloaded `setTileEntity` fallback.
- **High-Core-Count (e.g. 9800X3D, 8C/16T) Deadlocks & Race Conditions**:
  - `GenerationScheduler.drainDeferredRegionLocks`: closed the lost `drainAgain` wakeup window immediately after releasing `q.draining` without recursion (bounded retry loop).
  - `DoomlikeBuilderMixin`: added a `ThreadLocal<HashSet<Coords>>` same-thread re-entrancy guard and bounded `existing.get(15L, TimeUnit.SECONDS)` wait to avoid indefinite stalls.
  - `LycanitesExtendedWorldMixin`: fixed unlocked `loadedExtWorlds.get(world)` data race against non-concurrent map resize using a `volatile` `(lastWorld, lastExtWorld)` fast-path cache and synchronized map lookups/puts.

### Changed
- Synced `ModConfig.Concurrency.serializedGenerators` defaults to `"dungeonmobs."` and `"com.bobmowzie.mowziesmobs."` (matching `CompatRegistry` package rules and shipped config).
- Bumped version from `1.0.4` to `1.0.5` (`worldflow-1.0.5.jar`) and updated companion jar references to `chunkflow-1.0.3.jar` and `OTG-Flow-1.12.2-v9.7.3V.jar`.

## v1.0.4 - Final Hiatus Release & Version Bump (2026-12-27)

### Changed
- Bumped version from `1.0.3` to `1.0.4` (`worldflow-1.0.4.jar`) and updated companion jar references to `chunkflow-1.0.2.jar` and `OTG-Flow-1.12.2-v9.7.2V.jar` to avoid conflicts with prior releases.
- Enforced mutual hard dependencies across the Flow trio via acyclic Forge `required-after` ordering (`openterraingenerator` -> `chunkflow` -> `worldflow`) plus runtime `OTGFlow.isFlowEdition()` and `MissingModsException` checks.
- Updated `README.md`, `curseforge.md`, `RELEASE.md`, and `WorldFlowLateMixinLoader` / `WorldFlow` messages with indefinite hiatus status, exclusive `RLCraft Dregora v1.2.0-beta-3.1` target, backup/experimental disclaimer, and restored full CurseForge layout.
- Updated `gradle/scripts/dependencies.gradle` compileOnly path to `OTG-Flow-1.12.2-v9.7.2V.jar`.
- Latest radial spawn-burst scheduler optimizations (`SpawnBurstCoordinator` monotonic scoring, `publishableSet` cleanup, priority-ordered `lightLane`/`baseLane`, `LongAdder` hot counters).
- Verified with `model_check.py` (79 / 79 pass) and `verify_mixins.py` (148 mixin classes, 30 configs, 99 SRG refmap entries, 83 OTG-Flow ABI refs).

## v1.0.3 - Concurrency, Lighting, Six-Dimension & Pass 1-5 Update (2026-12-26)

### Release Defaults
- Disabled `enableTraceLogging`, `traceChunkFingerprints`, and gated `logMetricsNow()`, `[WF-SLOW-LIGHT]`, and `[WF-SLOW-PUB]` behind `WorldFlowTrace.isEnabled()` for clean, low-overhead release runs.
- `enableParallelGeneration`, `enableRegionLocking`, `decoupleLightStage`, and `enableAsyncChunkSend` default to `true`; `enableBiomePrefetcher` defaults to `false`.

### Architecture & Determinism
- Strict `FEATURES_DONE -> 3x3 Barrier -> LIGHT -> SPacketChunkData -> FULL` pipeline with asymmetric RW `AsyncRegionLock` (distance-2 parallel `LIGHT`, FIFO writer fairness, zero-partial-slot center reservations).
- Canonical `(cx, cz)` total order (`CanonicalOrder`) and lazy sparse LWW conflict resolution in `ProtoChunk` and `CascadeBlockBuffer` (compact primitive `BlockQueue`, batched TE ops, canonical entity/tick flush ordering, `WorldFlowEntityList` batch coalescing).
- Starlight-style `FlatLightPropagator` (primitive `int[]` queue, `3x3` `ExtendedBlockStorage` cache, `int[9]` section bitmap, darkening+brightening BFS, dirty section masks) and `LightDeltaBuffer` for seamless cross-chunk lighting.
- 3-tier `GenerationWorkerPool` (`lightLane` > `baseLane` > `FEATURES` shards, `LockSupport.parkNanos`, shard scaling `1..16`).
- `RYOW` 16-bit vertical section mask and published `3x3` `ProtoChunk` stencil fixing DynamicTrees bare/thin Skyroot skeletons and Underneath missing-block RMW gaps.
- `AsyncChunkPacketBuilder` off-thread `SPacketChunkData` encoding, global `16` pkt/tick budget, player-first forward-cone scheduling, ZGC-aware `MemoryBudget`, `DeadlockAndStallDetector`, `SilentErrorTracker`, and `ModVerificationReport`.

### Verified Six-Dimension Support & Mod Optimizations (30 Mixin Configs, 148 Classes)
- Verified corruption-free across **Overworld, Nether, The End, The Aether, The Underneath, and Lost Cities**.
- Added and optimized integrations across `OTG-Flow`, `BetterNether`, `DynamicTrees` (+ addons), `BetterCaves`, `BetterMineshafts`, `YungsLaw`, `LostCities`, `The Aether`, `VerticallyStackedDimensions` (DimStack), `Quark`, `Recurrent Complex`, `RLTweaker`, `Doomlike Dungeons`, `Roguelike Dungeons`, `BattleTowers`, `Ice and Fire`, `Lycanites Mobs`, `Biomes O' Plenty`, `CoralReef`, `IllagersPlus`, `Arachnid`, `NuclearCraft`, `Charm`, `SnowRealMagic`, `SRParasites`, `SereneSeasons`, `Alfheim`, `NoiseThreader`, `UniversalTweaks`, and `FancyMenu` (client FD-leak fix).
- Pass 5 measured wins on DregoraRL: `BO4Plot waitTot` `-71%`, `waitMax` `-70%`, `holdTot` `-59%`, `holdMax` `-71%`, `Obj loadTot` `-52%`, `TreeGen` `-56%`, `CustomObjectGen` `-80%`, `doPop` `-29%`, `RLock` `4,270 / 4,270` immediate (`cont=0`), `err=0`, `SerialFB=0`.
- Verified with `model_check.py` (75 / 75 pass) and `verify_mixins.py` (148 mixin classes, 30 configs, 97 SRG refmap entries, 83 OTG-Flow ABI refs).

## v1.0.2 - 2026-10-20

### Optional integrations / standalone
- New Mixin config plugin uses Forge `Loader.isModLoaded` to skip RC/BOP/Roguelike/
  NC/OTG mixins when those mods are absent. Previously the optional mixin classes
  could be loaded on a bare server.
- Verified on **plain Forge 1.12.2-14.23.5.2864** (Java 8) with MixinBooter **11.8**:
  WorldFlow alone boots and benches 289 chunks at 45.7 c/s, 0 errors.
  MixinBooter 10.2 fails (`MixinTargetAlreadyLoadedException` on World); use 11.8.
- Biomes O' Plenty (a non-OTG generation mod) on the same plain Forge: 36.4 c/s,
  0 errors; unknown generators stay on the serialized safety path.

### Memory (heap dump analysis)
- Eclipse MAT on a live 4.4 GB heap dump: no WorldFlow plotter leak. Largest
  retainers were OTG's global BO4 object definitions (1,998 objects / 522 MB,
  plus 747 MB NBT) and OTG's `CachedBiomeGenerator` (403 MB): the pack's fixed
  structures and the biome cache.
- Capped OTG's biome cache from 4096 to 512 entries and the per-worker read cache
  from 8192 to 512. Saves roughly 250-300 MB at steady state.
- The 8 GB heap was mostly ZGC headroom over a ~4.4 GB live set; 12 GB is the
  recommended heap for the full Dregora pack.

### Stability
- Worker entity spawns are staged and spawned on the server thread (fixes Aether's
  `world.loadedEntityList` tick CME / hard crash).
- Per-generator exception isolation: one mod generator failure no longer fails the
  whole chunk; remaining generators run and the chunk publishes normally.
- BOP grass/plant missing-variant guards; OTG smoothing null guard + per-structure
  spawn lock; carver cache 8192 -> 2048; staging cap/trim + persisted staging cleanup.

## v1.0.1 - 2026-10-20

### placeTree NPE
- `ForgeWorld.world` is a plain public field written by `provideWorldInstance`.
  Worker threads can observe a stale null and `placeTree` then calls
  `World.getBlockState` on null. A GETFIELD redirect now falls back to the
  pipeline worker's `ThreadLocalWorldView` world and logs the event. The true fix
  is a volatile/init barrier on that OTG field; the guard removes the NPE and keeps
  tree writes inside the proto view.

### Diagnostics
- `/worldflow otgstats` reports worldInfoChunks / plotter cache regions, filled
  slots, unique structures, frequency maps, staged block/chunk counts and heap.

### Memory investigation (correcting the v1.0.0 note)
- The parallel plotter's own caches are small: startup 0 regions; after a fresh r8
  area only 8 regions / 80,000 slots / 33 unique worldInfo structures and 7 unique
  plotter structures (live `LocalMaterialData[]` 14 MB).
- The 3 GB of `LocalMaterialData[]` seen in the long soak is the **global BO4/BO3
  structure definition cache** (BO3BlockFunction 485k, millions of NBT tags/material
  arrays) loaded lazily when `getObjectByName` is called for the biome structure
  names. It is not the plotter's per-chunk cache and is not freed.
- The 8 GB heap was therefore headroom/GC pressure: ~3 GB definitions + staged
  blocks (6.6M / ~260 MB) + chunks/NBT + ZGC churn. 12 GB is recommended for a full
  Dregora world; the parallel plotter increases allocation rate but is not leaking
  the plot cache.
- Fresh r8 staging measurement: 42,287 staged blocks across 53 chunks; unloadarea
  discards the area, the remaining frontier is bounded.

## v1.0.0 - 2026-10-20

### Parallel OTG plotter (experimental)
- OTG's `CustomStructurePlotter` can run on a 4-thread pool (binary patch,
  `-Dworldflow.plotThreads=N`). The 4-thread patch is **not shipped as the
  default**: a long contiguous soak filled the 8 GB heap through the OTG structure
  cache. The stable install uses one plotter thread.
- The pipeline, per-resource OTG resources, save/TE/RC fixes below are included
  regardless.
- Per-coordinate striped locks (64 shards) replace the 100x100 region locks:
  plots for the same chunk serialize, everything else runs in parallel.
- `structureNamesPerChunk` scratch is thread-local and bounded (4,096 entries per
  thread); cross-region scans no longer share mutable lists.
- The planner's one-time spawn plot uses an `AtomicBoolean` and runs before the
  caller takes its own coordinate lock, so no two coordinate locks are ever held.
- Shared structure/frequency maps stay under the single cache lock, which is a
  leaf: lock order is spawn-CAS -> one coordinate lock -> cache lock.
- Fixed a mass-fallback bug: `ConcurrentHashMap` rejects null values, and the plot
  fast cache stored `null`; it now stores `Boolean.TRUE`. This alone removed 4,606
  NPE fallbacks in the first fork test.
- `BO4Config.timesSpawned` increments under the cache lock.

### Pipeline correctness
- CARVERS-only neighbour holders now finish atomically (`tryFinishCarverOnly`):
  a FULL request either upgrades the holder before it is removed or creates a new
  holder. This removes the edge-chunk self-heals seen in benchmarks.
- Intentional unloads of neighbour-only holders no longer log a warning with a
  stack trace; real incomplete holders still do.
- OTG `ResourceProcessEvent` dispatch is locked per listener instance, so Charm's
  `VillageDecorations` can no longer throw CMEs while unrelated listeners still run
  in parallel.
- Serialized third-party generators take the world-gen lock again; Recurrent
  Complex and Charm share village structure state across mods.
- Per-mod generator locks are used for the serialized path, but the world-gen lock
  remains the cross-mod ordering point.

### Tile entities
- Block writes to already-loaded chunks now create the TileEntity (`Chunk.setBlockState`
  bypasses `World.setBlockState`'s TE creation). Same-state proto rewrites also create
  a missing TE. Fixes the remaining Roguelike `setLootTable` NPE and keeps chest loot.

### OTG base generation
- The parallel OTG terrain path now supplies a thread-local `ForgeChunkBuffer`
  to `getHighestBlockInCurrentlyPopulatingChunk` through an accessor + redirect.
  Previously the synchronized `getBlocks` path was bypassed, the shared
  `chunkBuffer` field stayed null, and woodland-mansion starts threw NPEs.
- Pending-request admission is blocked during the save window, so `unloadarea`
  drops cannot start features while `saveAll` iterates saved data.
- Staged-block lookups create a missing TileEntity from the staged state (chest
  loot tables in cross-chunk structures).

- Recurrent Complex's `WorldStructureGenerationData` now uses concurrent sets/maps
  and set-multimaps, so `MapStorage.saveAll` iterates weakly consistent snapshots
  even if a structure worker adds an entry in the same tick. This removes the
  remaining `MapStorage` ConcurrentModificationException.

- Roguelike's `setLootTable` now recreates a missing chest/TE at the target
  position and sets the table; if that is impossible it skips instead of throwing
  an NPE. Removes the last recurring dungeon error.

### Save correctness
- `awaitQuiesce` now honors the save window as well as the quiesce window; external
  producers (bench/pregen) stay blocked for the whole `WorldServer.saveAll`, not
  just the drain. Previously the window ended before the save and Recurrent
  Complex's `WorldStructureGenerationData` could be mutated during iteration.
- The save drain waits for active/queued base and feature workers, including
  workers whose holders were dropped by `unloadarea`. This removes the
  `MapStorage` ConcurrentModificationException during auto-saves.
- Save window is bounded at 120 s and auto-expires if a save never reports back.

### Memory / lifecycle
- The plotter's fast cache is capped at 65,536 entries.
- `/worldflow unloadarea` discards staged blocks, ticks, entities and tile
  entities for the unloaded area, so repeated pre-generation cycles do not retain
  `StagedBlock` trees.
- `/worldflow bench` reports heap after each area; the soak script samples it.

### Deterministic mode
- `-Dworldflow.deterministic=true` forces one base worker, one feature worker and
  one plot thread. Chunk order is preserved and decoration is bit-identical.
- Default mode is fully parallel. Terrain is bit-identical in both modes;
  decoration order is only guaranteed in deterministic mode.

### Validation
- Radius-32 (4,225 chunks) fresh-area runs: 0 fallbacks, 0 CMEs, 0 crashes,
  0 self-heals.
- Two-hour soak on fresh radius-16 areas with unloadarea: see `state/soak.log`.
- Real Dregora backup: 3,109 `.mca`, 2,639,510 chunks, 0 structural errors.

### Known limitations
- Fast-mode decoration order is not reproducible.
- Dell EC clamp: ~27 chunks/s average on the 65 W Lenovo adapter; genuine Dell
  90 W USB-C removes it.
- The save window waits for in-flight plots (bounded).

## v1.0.0-rc1 - 2026-10-19

### Determinism
- **Terrain is bit-identical across independent runs**: biomes, heightmap and base
  sections matched 81/81 samples at several centres and 12/12 chunks between two
  independently generated worlds with the same seed.
- **Decoration is near-identical, not bit-identical**: 0.2–0.7 % of blocks differ
  between independent runs (random block variants / structure internals). Cause is
  order-dependent stateful generation (OTG structure cache and similar); terrain is
  unaffected. Tracked for a follow-up ordered-execution change.

### Thread safety / correctness
- Serialized Recurrent Complex's `MapGenStructureHook` and OTG's default-structure
  pass. Previously raced and threw ~44,000 NPEs per session, silently producing
  undecorated fallback chunks.
- OTG's `ObjectSpawner` is single-threaded per world (shared `rand`, cascade flags,
  biome cache, BO4 cache). The old 64-way sharded lock only protected the plotter
  against itself; replaced with one global population lock.
- Synchronized `CustomObjectGen.getObjects` lazy list fill (CME).
- Unknown `IWorldGenerator`s now default to `SERIALIZE` (`Serialize Unknown
  Generators=true`).
- World saves quiesce the pipeline and drain for up to 60 s across the whole
  `WorldServer.saveAll` window; fixes `MapStorage` ConcurrentModificationException
  from Recurrent Complex saved data.
- Tile entities are created/removed with proto block writes and staged cross-chunk
  blocks carry a live TE (Roguelike Dungeons loot chests).
- Off-thread base-generation failure retries terrain on the main thread instead of
  publishing a partial, undecorated chunk.
- Fixed orphaned holder futures that stalled benchmarks at 97 % (unconditional
  `inFlight.put` during pending promotion).

### Performance
- Allocation-free worker block reads + neighbourhood cache: feature stage ~16 %
  faster at identical clocks.
- Optional explicit BaseGen/Features split: `/worldflow bench <r> <workers> <x> <z>
  [baseThreads]`.

### Tooling
- `/worldflow hashchunk <x> <z> [terrain]`: canonical SHA-256 over blocks, biomes,
  heightmap and tile entities (terrain mode hashes a fresh `generateChunk`).
- Bench watchdog self-heals orphaned futures and reports stalls sooner.
- `diffarea` forces a 5×5 loaded neighbourhood so reference generation is fair.

### Known limitations
- Dell EC power clamp on unrecognised USB-C adapters: sustained throughput is
  limited to roughly 27 c/s average on the 65 W Lenovo unit. A genuine Dell 90 W
  USB-C adapter (HA90NM190 / 492-BBUU) removes the clamp.
- Decoration reproducibility as described above.
