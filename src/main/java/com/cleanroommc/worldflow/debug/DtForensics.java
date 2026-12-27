package com.cleanroommc.worldflow.debug;

import com.cleanroommc.worldflow.WorldFlow;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;

import javax.annotation.Nullable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * High-signal, low-overhead forensic telemetry for DynamicTrees worldgen,
 * RYOW stagedOverlay hits/misses, LWW cross-chunk drops, PublishManager pacing,
 * and SnowGenerator warm-chunk skips.
 *
 * <p>All anomaly events are written losslessly to {@code dt-forensics.tsv} inside the
 * active {@link WorldFlowTrace} directory, plus rate-limited WARN summaries in
 * {@code latest.log}. Happy-path logging is strictly sampled.</p>
 */
public final class DtForensics {

    private DtForensics() {}

    // --- DynamicTrees lifecycle counters ---
    public static final AtomicLong DT_GEN_CALLS = new AtomicLong();
    public static final AtomicLong DT_GEN_AETHER_CALLS = new AtomicLong();
    public static final AtomicLong DT_BRANCH_NULL = new AtomicLong();
    public static final AtomicLong DT_FRANKENTREE = new AtomicLong();
    public static final AtomicLong DT_SIGNAL_FOUND = new AtomicLong();
    public static final AtomicLong DT_SIGNAL_OVERFLOW = new AtomicLong();
    public static final AtomicLong DT_NO_LEAVES = new AtomicLong();
    public static final AtomicLong DT_RADIUS_STUCK_1 = new AtomicLong();
    public static final AtomicLong DT_ROOT_REVERTED_WITH_BRANCH = new AtomicLong();
    public static final AtomicLong DT_HANDLE_ROT_KILLED = new AtomicLong();
    public static final AtomicLong DT_FORK_DISABLED_EARLY = new AtomicLong();
    public static final AtomicLong DT_SLOPPY_BREAK_ON_WORKER = new AtomicLong();
    public static final AtomicLong DT_SLOPPY_BREAK_SUPPRESSED = new AtomicLong();
    public static final AtomicLong DT_LWW_BRANCH_UPGRADES = new AtomicLong();
    public static final AtomicLong DT_CROSS_CHUNK_TREES = new AtomicLong();
    public static final AtomicLong DT_CROSS_CHUNK_PUB_TREES = new AtomicLong();
    public static final AtomicLong DT_MAKETREE_CONCURRENT_HITS = new AtomicLong();
    public static final AtomicLong DT_MAKETREE_MAX_CONCURRENCY = new AtomicLong();
    public static final AtomicInteger DT_MAKETREE_ACTIVE = new AtomicInteger();
    public static final AtomicLong DT_MAKETREE_FAIL_GEN = new AtomicLong();
    public static final AtomicLong DT_MAKETREE_FAIL_GEN_AETHER = new AtomicLong();
    public static final AtomicLong DT_MAKETREE_GEN_OK = new AtomicLong();
    public static final AtomicLong DT_MAKETREE_GEN_OK_AETHER = new AtomicLong();
    public static final AtomicLong DT_STAGE_WRITES = new AtomicLong();
    public static final AtomicLong DT_LWW_DROPS = new AtomicLong();
    public static final AtomicLong DT_LWW_WIN_OVERRIDES = new AtomicLong();
    public static final AtomicLong DT_REVERT_BYPASS = new AtomicLong();

    // --- Global RYOW / LWW / Snow / Publish perf counters ---
    public static final AtomicLong RYOW_OVERLAY_HITS = new AtomicLong();
    public static final AtomicLong RYOW_OVERLAY_MISSES = new AtomicLong();
    public static final AtomicLong PUB_CROSS_CHUNK_WRITES = new AtomicLong();
    public static final AtomicLong LWW_DROPS_TOTAL = new AtomicLong();
    public static final AtomicLong REVERT_BYPASS_TOTAL = new AtomicLong();
    public static final AtomicLong SNOW_SKIP_NON_SKY = new AtomicLong();
    public static final AtomicLong SNOW_SKIP_WARM = new AtomicLong();
    public static final AtomicLong SNOW_RAN_FULL = new AtomicLong();
    public static final AtomicLong SNOW_RAN_NANOS = new AtomicLong();

    private static final AtomicLong HEALTHY_GLOBAL_SAMPLES = new AtomicLong();
    private static final AtomicLong HEALTHY_AETHER_SAMPLES = new AtomicLong();
    private static final AtomicLong LAST_WARN_MS = new AtomicLong();
    private static final AtomicLong WARN_EVENTS_LOGGED = new AtomicLong();
    private static final AtomicLong DT_LWW_LOGGED = new AtomicLong();
    private static final AtomicLong DT_STAGE_LOGGED = new AtomicLong();

    /** Per-thread active JoCode.generate() frame (supports recursive secondChanceRegen). */
    public static final class TreeFrame {
        public int depth;
        public int dim;
        public int centerCx;
        public int centerCz;
        public String species;
        public String facing;
        public String joCode;
        public int radius;
        public boolean careful;
        public boolean secondChance;
        public int rootX, rootY, rootZ;
        public boolean hasRoot;
        public String rootStateStart;
        public String treeStateAtRead;
        public boolean treeBranchNull;
        public int treeRadiusAtRead = -1;
        public boolean analyseCalled;
        public boolean signalFound;
        public boolean signalOverflow;
        public int signalDepth;
        public boolean frankentreeCalled;
        public int forkAttempted;
        public int forkPlaced;
        public boolean forkDisabled;
        public String forkFirstFail;
        public int leafInBounds;
        public int leafOob;
        public int leafStatesBuilt;
        public int endsCount = -1;
        public boolean handleRotCalled;
        public boolean handleRotKilled;
        public boolean postGenCalled;
        public boolean crossChunk;
        public boolean touchedPublishedChunk;
        public boolean anyStagedInTree;
        public long startNanos;
        public String rootProbeAtRead;
        public String treeProbeAtRead;
        public Object speciesRef;
        public byte[] instructionsRef;
        public IBlockState rootStateStartRef;
        public IBlockState treeStateAtReadRef;

        public String ensureSpecies() {
            if (this.species == null) {
                this.species = this.speciesRef != null ? String.valueOf(this.speciesRef) : "null";
            }
            return this.species;
        }

        public String ensureJoCode() {
            if (this.joCode == null) {
                try {
                    this.joCode = this.instructionsRef != null
                            ? com.ferreusveritas.dynamictrees.worldgen.JoCode.encode(this.instructionsRef) : "?";
                } catch (Throwable ignored) {
                    this.joCode = "?";
                }
            }
            return this.joCode;
        }

        public void reset() {
            this.dim = 0;
            this.centerCx = 0;
            this.centerCz = 0;
            this.species = null;
            this.facing = "?";
            this.joCode = null;
            this.speciesRef = null;
            this.instructionsRef = null;
            this.rootStateStartRef = null;
            this.treeStateAtReadRef = null;
            this.radius = 0;
            this.careful = false;
            this.secondChance = false;
            this.rootX = this.rootY = this.rootZ = 0;
            this.hasRoot = false;
            this.rootStateStart = null;
            this.treeStateAtRead = null;
            this.treeBranchNull = false;
            this.treeRadiusAtRead = -1;
            this.analyseCalled = false;
            this.signalFound = false;
            this.signalOverflow = false;
            this.signalDepth = 0;
            this.frankentreeCalled = false;
            this.forkAttempted = 0;
            this.forkPlaced = 0;
            this.forkDisabled = false;
            this.forkFirstFail = null;
            this.leafInBounds = 0;
            this.leafOob = 0;
            this.leafStatesBuilt = 0;
            this.endsCount = -1;
            this.handleRotCalled = false;
            this.handleRotKilled = false;
            this.postGenCalled = false;
            this.crossChunk = false;
            this.touchedPublishedChunk = false;
            this.anyStagedInTree = false;
            this.startNanos = 0L;
            this.rootProbeAtRead = null;
            this.treeProbeAtRead = null;
        }
    }

    private static final ThreadLocal<TreeFrame> ACTIVE_FRAME = ThreadLocal.withInitial(TreeFrame::new);

    public static TreeFrame currentFrame() {
        return ACTIVE_FRAME.get();
    }

    public static boolean isInsideJoCode() {
        return ACTIVE_FRAME.get().depth > 0;
    }

    public static void noteStageWrite(BlockPos pos, IBlockState state, String reason) {
        TreeFrame f = ACTIVE_FRAME.get();
        if (f.depth <= 0) {
            return;
        }
        f.touchedPublishedChunk = true;
        f.anyStagedInTree = true;
        long n = DT_STAGE_WRITES.incrementAndGet();
        if (n <= 400L || (f.dim == 4 && n <= 1200L)) {
            long logged = DT_STAGE_LOGGED.incrementAndGet();
            if (logged <= 800L) {
                WorldFlowTrace.logDt("DT_STAGE", f.dim, f.centerCx, f.centerCz,
                        f.rootX, f.rootY, f.rootZ, f.ensureSpecies(), f.facing, f.radius, f.careful,
                        "pos=" + fmtPos(pos) + " state=" + fmtState(state) + " reason=" + reason
                                + " code=" + f.ensureJoCode());
            }
        }
    }

    public static void noteRevertBypass(BlockPos pos, IBlockState state) {
        REVERT_BYPASS_TOTAL.incrementAndGet();
        TreeFrame f = ACTIVE_FRAME.get();
        if (f.depth > 0) {
            long n = DT_REVERT_BYPASS.incrementAndGet();
            if (n <= 200L) {
                WorldFlowTrace.logDt("DT_REVERT_BYPASS", f.dim, f.centerCx, f.centerCz,
                        f.rootX, f.rootY, f.rootZ, f.ensureSpecies(), f.facing, f.radius, f.careful,
                        "pos=" + fmtPos(pos) + " state=" + fmtState(state));
            }
        }
    }

    public static void noteLwwDrop(int dim, BlockPos pos, IBlockState droppedState,
                                   long newRank, long newSeq, long winRank, long winSeq) {
        LWW_DROPS_TOTAL.incrementAndGet();
        TreeFrame f = ACTIVE_FRAME.get();
        boolean isDt = f.depth > 0 || isDtState(droppedState);
        if (isDt) {
            DT_LWW_DROPS.incrementAndGet();
            long n = DT_LWW_LOGGED.incrementAndGet();
            if (n <= 500L) {
                WorldFlowTrace.logDt("DT_LWW_DROP", dim, pos.getX() >> 4, pos.getZ() >> 4,
                        f.rootX, f.rootY, f.rootZ, f.ensureSpecies(), f.facing, f.radius, f.careful,
                        "pos=" + fmtPos(pos) + " dropped=" + fmtState(droppedState)
                                + " new=(" + newRank + "," + newSeq + ") win=(" + winRank + "," + winSeq + ")");
            }
        }
    }

    public static boolean isDtBranchState(@Nullable IBlockState state) {
        if (state == null) {
            return false;
        }
        String name = state.getBlock().getClass().getName();
        return name.contains("BlockBranch");
    }

    public static boolean isDtRootyState(@Nullable IBlockState state) {
        if (state == null) {
            return false;
        }
        String name = state.getBlock().getClass().getName();
        return name.contains("BlockRooty");
    }

    public static boolean isDtState(@Nullable IBlockState state) {
        if (state == null) {
            return false;
        }
        String name = state.getBlock().getClass().getName();
        return name.contains("dynamictrees");
    }

    public static boolean shouldSampleHealthy(int dim) {
        if (dim == 4) {
            long n = HEALTHY_AETHER_SAMPLES.incrementAndGet();
            return n <= 20L || (n % 50L) == 0L;
        }
        long n = HEALTHY_GLOBAL_SAMPLES.incrementAndGet();
        return n <= 25L || (n % 200L) == 0L;
    }

    public static void emitAnomalyOrWarn(String event, TreeFrame f, String details) {
        String sp = f.ensureSpecies();
        WorldFlowTrace.logDt(event, f.dim, f.centerCx, f.centerCz,
                f.rootX, f.rootY, f.rootZ, sp, f.facing, f.radius, f.careful, details);
        long total = WARN_EVENTS_LOGGED.incrementAndGet();
        long now = System.currentTimeMillis();
        long prev = LAST_WARN_MS.get();
        if (total <= 15L || (now - prev >= 5_000L && LAST_WARN_MS.compareAndSet(prev, now))) {
            WorldFlow.LOGGER.warn("[WF-DT-DIAG] {} #{} dim={} center=[{},{}] root=[{},{},{}] sp={} r={} details={}",
                    event, total, f.dim, f.centerCx, f.centerCz,
                    f.rootX, f.rootY, f.rootZ, sp, f.radius, details);
        }
    }

    public static String fmtPos(@Nullable BlockPos pos) {
        return pos == null ? "null" : (pos.getX() + "," + pos.getY() + "," + pos.getZ());
    }

    public static String fmtState(@Nullable IBlockState state) {
        if (state == null) {
            return "null";
        }
        String s = state.toString();
        return s.length() > 80 ? s.substring(0, 80) : s;
    }

    public static String snapshot() {
        long sRuns = SNOW_RAN_FULL.get();
        double sAvgMs = sRuns > 0 ? (SNOW_RAN_NANOS.get() / 1_000_000.0 / sRuns) : 0.0;
        return String.format(java.util.Locale.ROOT,
                "DT=[gen=%d(a=%d) ok=%d(a=%d) fail=%d(a=%d) bNull=%d frank=%d sigF=%d sigO=%d noLeaf=%d r1=%d rootRev=%d rotK=%d forkDis=%d sloppyW=%d(sup=%d) lwwUpg=%d xCh=%d xPub=%d stgW=%d lwwDrop=%d mtConc=%d(max=%d)] "
                        + "RYOW=[hit=%d miss=%d pubX=%d revByp=%d lwwDrop=%d] "
                        + "Snow=[skipNoSky=%d skipWarm=%d ran=%d avg=%.3fms]",
                DT_GEN_CALLS.get(), DT_GEN_AETHER_CALLS.get(),
                DT_MAKETREE_GEN_OK.get(), DT_MAKETREE_GEN_OK_AETHER.get(),
                DT_MAKETREE_FAIL_GEN.get(), DT_MAKETREE_FAIL_GEN_AETHER.get(),
                DT_BRANCH_NULL.get(), DT_FRANKENTREE.get(),
                DT_SIGNAL_FOUND.get(), DT_SIGNAL_OVERFLOW.get(),
                DT_NO_LEAVES.get(), DT_RADIUS_STUCK_1.get(),
                DT_ROOT_REVERTED_WITH_BRANCH.get(), DT_HANDLE_ROT_KILLED.get(),
                DT_FORK_DISABLED_EARLY.get(), DT_SLOPPY_BREAK_ON_WORKER.get(), DT_SLOPPY_BREAK_SUPPRESSED.get(),
                DT_LWW_BRANCH_UPGRADES.get(),
                DT_CROSS_CHUNK_TREES.get(), DT_CROSS_CHUNK_PUB_TREES.get(),
                DT_STAGE_WRITES.get(), DT_LWW_DROPS.get(),
                DT_MAKETREE_CONCURRENT_HITS.get(), DT_MAKETREE_MAX_CONCURRENCY.get(),
                RYOW_OVERLAY_HITS.get(), RYOW_OVERLAY_MISSES.get(),
                PUB_CROSS_CHUNK_WRITES.get(), REVERT_BYPASS_TOTAL.get(), LWW_DROPS_TOTAL.get(),
                SNOW_SKIP_NON_SKY.get(), SNOW_SKIP_WARM.get(), sRuns, sAvgMs);
    }
}
