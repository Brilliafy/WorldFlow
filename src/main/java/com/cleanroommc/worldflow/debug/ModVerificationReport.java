package com.cleanroommc.worldflow.debug;

import com.cleanroommc.worldflow.WorldFlowLateMixinLoader;
import com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer;
import com.cleanroommc.worldflow.pipeline.AsyncRegionLock;
import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import com.cleanroommc.worldflow.pipeline.GenerationWorkerPool;
import com.cleanroommc.worldflow.pipeline.PublishManager;
import com.cleanroommc.worldflow.pipeline.StageExecutors;
import com.cleanroommc.worldflow.pipeline.compat.AetherMetrics;
import com.cleanroommc.worldflow.pipeline.compat.BetterNetherMetrics;
import com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight;
import com.cleanroommc.worldflow.pipeline.lighting.FlatLightPropagator;
import com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder;
import com.cleanroommc.worldflow.pipeline.otg.MemoryBudget;
import com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler;
import com.cleanroommc.worldflow.pipeline.structure.StructureNbtStager;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified end-to-end verification report across WorldFlow, OTG-Flow, and ChunkFlow.
 * Emits a compact one-line status summary during play and writes a full
 * {@code verification-report.txt} inside {@code logs/worldflow-trace-<ts>/} periodically
 * and on shutdown. Never throws into generation or shutdown code.
 */
public final class ModVerificationReport {

    private ModVerificationReport() {}

    public static int countOpenFds() {
        try {
            File fdDir = new File("/proc/self/fd");
            String[] entries = fdDir.list();
            return entries != null ? entries.length : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String safeStaticMethod(String className, String methodName) {
        try {
            Class<?> c = Class.forName(className);
            Method m = c.getMethod(methodName);
            Object res = m.invoke(null);
            return res != null ? String.valueOf(res) : "null";
        } catch (Throwable t) {
            return "n/a(" + t.getClass().getSimpleName() + ")";
        }
    }

    private static long[] readChunkFlowMetrics() {
        try {
            Class<?> c = Class.forName("com.cleanroommc.chunkflow.io.ChunkFlowMetrics");
            Object res = c.getMethod("snapshot").invoke(null);
            return res instanceof long[] ? (long[]) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readDirectionalChunkStats() {
        try {
            Class<?> c = Class.forName("com.cleanroommc.chunkflow.directional.DirectionalChunkHelper");
            long total = readStaticAtomicLong(c, "TOTAL_CALLS");
            long biased = readStaticAtomicLong(c, "DIRECTIONAL_BIASED_CALLS");
            long boosted = readStaticAtomicLong(c, "FORWARD_CHUNKS_BOOSTED");
            return "total=" + total + " biased=" + biased + " boosted=" + boosted;
        } catch (Throwable t) {
            return "n/a";
        }
    }

    private static long readStaticAtomicLong(Class<?> c, String fieldName) throws Exception {
        Field f = c.getField(fieldName);
        Object v = f.get(null);
        return v instanceof AtomicLong ? ((AtomicLong) v).get() : -1L;
    }

    private static String status(boolean pass, boolean warnOnly) {
        if (pass) return "PASS";
        return warnOnly ? "WARN" : "FAIL";
    }

    public static String compactSummary(boolean isShutdown) {
        long lightErr = AlfheimThreadLocalLight.LIGHT_ERROR_COUNT.get();
        long pktFail = AsyncChunkPacketBuilder.FAILED_COUNT.get();
        long dtBNull = DtForensics.DT_BRANCH_NULL.get();
        long dtSloppy = DtForensics.DT_SLOPPY_BREAK_ON_WORKER.get();
        long dtRootRev = DtForensics.DT_ROOT_REVERTED_WITH_BRANCH.get();
        long dtLwwDrop = DtForensics.DT_LWW_DROPS.get();
        long dtMtConc = DtForensics.DT_MAKETREE_CONCURRENT_HITS.get();
        AsyncRegionLock.MetricsSnapshot rl = AsyncRegionLock.aggregateMetrics();
        long[] cf = readChunkFlowMetrics();
        long cfPend = cf != null ? cf[5] : -1L;
        int fds = countOpenFds();
        long drops = WorldFlowTrace.TRACE_DROPPED.get()
                + WorldFlowTrace.FP_DROPPED.get()
                + WorldFlowTrace.DT_DROPPED.get();
        long deadlocks = DeadlockAndStallDetector.DEADLOCKS_FOUND.get();
        long silentErrs = SilentErrorTracker.totalCount();
        List<String> cfgs = WorldFlowLateMixinLoader.LAST_LOADED_CONFIGS;
        int cfgCount = cfgs != null ? cfgs.size() : -1;

        boolean ok = lightErr == 0 && pktFail == 0 && dtBNull == 0 && dtSloppy == 0
                && dtRootRev == 0 && dtLwwDrop == 0 && deadlocks == 0 && (fds < 0 || fds < 1000)
                && (!isShutdown || (rl.activeTokens == 0 && rl.activeSlots == 0 && cfPend <= 0));
        return String.format(Locale.ROOT,
                "overall=%s cfgs=%d fds=%d deadlocks=%d stallDumps=%d silentErr=%d lightErr=%d pktFail=%d dt(bNull=%d,frank=%d,r1=%d,noLeaf=%d,rootRev=%d,sloppyW=%d,lwwDrop=%d,mtConc=%d) "
                        + "rlock(tok=%d,slots=%d) cfPend=%d drops=%d",
                ok ? "OK" : "CHECK", cfgCount, fds, deadlocks, DeadlockAndStallDetector.STALL_DUMPS.get(), silentErrs,
                lightErr, pktFail,
                dtBNull, DtForensics.DT_FRANKENTREE.get(), DtForensics.DT_RADIUS_STUCK_1.get(),
                DtForensics.DT_NO_LEAVES.get(), dtRootRev, dtSloppy, dtLwwDrop, dtMtConc,
                rl.activeTokens, rl.activeSlots, cfPend, drops);
    }

    public static void writeReport(File traceDir, boolean isShutdown) {
        if (traceDir == null) {
            return;
        }
        try {
            File out = new File(traceDir, "verification-report.txt");
            try (PrintWriter w = new PrintWriter(new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(out, false), StandardCharsets.UTF_8), 1 << 14), false)) {
                GenerationScheduler gs = GenerationScheduler.getInstance();
                PublishManager pm = PublishManager.INSTANCE;
                CascadeBlockBuffer cb = CascadeBlockBuffer.INSTANCE;
                AsyncRegionLock.MetricsSnapshot rl = AsyncRegionLock.aggregateMetrics();
                GenerationWorkerPool.StealingPool sp = GenerationWorkerPool.getInstance().getStealingPool();
                long[] cf = readChunkFlowMetrics();
                int fds = countOpenFds();

                w.println("=== WORLDFLOW / OTG-FLOW / CHUNKFLOW VERIFICATION REPORT ===");
                w.println("timestamp=" + new Date() + " shutdown=" + isShutdown);
                w.println("compact=" + compactSummary(isShutdown));
                w.println();

                w.println("--- INVARIANTS CHECKLIST ---");
                w.println("[" + status(AlfheimThreadLocalLight.LIGHT_ERROR_COUNT.get() == 0, false) + "] light_errors=" + AlfheimThreadLocalLight.LIGHT_ERROR_COUNT.get());
                w.println("[" + status(AsyncChunkPacketBuilder.FAILED_COUNT.get() == 0, false) + "] pkt_failed=" + AsyncChunkPacketBuilder.FAILED_COUNT.get());
                w.println("[" + status(DtForensics.DT_BRANCH_NULL.get() == 0, false) + "] dt_branch_null=" + DtForensics.DT_BRANCH_NULL.get());
                w.println("[" + status(DtForensics.DT_ROOT_REVERTED_WITH_BRANCH.get() == 0, false) + "] dt_root_reverted_with_branch=" + DtForensics.DT_ROOT_REVERTED_WITH_BRANCH.get());
                w.println("[" + status(DtForensics.DT_SLOPPY_BREAK_ON_WORKER.get() == 0, false) + "] dt_sloppy_break_on_worker=" + DtForensics.DT_SLOPPY_BREAK_ON_WORKER.get());
                w.println("[" + status(DtForensics.DT_LWW_DROPS.get() == 0, false) + "] dt_lww_drops=" + DtForensics.DT_LWW_DROPS.get());
                w.println("[" + status(DtForensics.DT_RADIUS_STUCK_1.get() == 0, true) + "] dt_radius_stuck_1=" + DtForensics.DT_RADIUS_STUCK_1.get());
                w.println("[" + status(DtForensics.DT_NO_LEAVES.get() == 0, true) + "] dt_no_leaves=" + DtForensics.DT_NO_LEAVES.get());
                w.println("[" + status(DtForensics.DT_FRANKENTREE.get() == 0, true) + "] dt_frankentree=" + DtForensics.DT_FRANKENTREE.get());
                w.println("[" + status(DtForensics.DT_MAKETREE_CONCURRENT_HITS.get() == 0, true) + "] dt_maketree_concurrent_hits=" + DtForensics.DT_MAKETREE_CONCURRENT_HITS.get()
                        + " (max=" + DtForensics.DT_MAKETREE_MAX_CONCURRENCY.get() + ")");
                w.println("[" + status(!isShutdown || rl.activeTokens == 0, false) + "] rlock_active_tokens=" + rl.activeTokens);
                w.println("[" + status(!isShutdown || rl.activeSlots == 0, false) + "] rlock_active_slots=" + rl.activeSlots);
                w.println("[" + status(cf == null || !isShutdown || cf[5] == 0, false) + "] chunkflow_save_pending=" + (cf != null ? cf[5] : -1));
                w.println("[" + status(fds < 0 || fds < 1000, false) + "] open_fds=" + fds);
                w.println("[" + status(DeadlockAndStallDetector.DEADLOCKS_FOUND.get() == 0, false) + "] deadlocks_found=" + DeadlockAndStallDetector.DEADLOCKS_FOUND.get());
                w.println("[" + status(DeadlockAndStallDetector.STALL_DUMPS.get() == 0, true) + "] stall_dumps=" + DeadlockAndStallDetector.STALL_DUMPS.get()
                        + " maxWorkerTaskAgeMs=" + DeadlockAndStallDetector.MAX_WORKER_TASK_AGE_MS.get());
                w.println("[" + status(SilentErrorTracker.totalCount() == 0, true) + "] silent_errors=" + SilentErrorTracker.totalCount()
                        + " top=[" + SilentErrorTracker.snapshot() + "]");
                w.println("[" + status(WorldFlowTrace.TRACE_DROPPED.get() == 0 && WorldFlowTrace.FP_DROPPED.get() == 0 && WorldFlowTrace.DT_DROPPED.get() == 0, true)
                        + "] trace_drops=" + WorldFlowTrace.TRACE_DROPPED.get()
                        + " fp_drops=" + WorldFlowTrace.FP_DROPPED.get()
                        + " dt_drops=" + WorldFlowTrace.DT_DROPPED.get());
                w.println();

                w.println("--- LOADED MIXIN CONFIGS ---");
                List<String> cfgs = WorldFlowLateMixinLoader.LAST_LOADED_CONFIGS;
                if (cfgs != null) {
                    w.println("count=" + cfgs.size());
                    for (String cfg : cfgs) {
                        w.println("  - " + cfg);
                    }
                } else {
                    w.println("count=unknown (not recorded)");
                }
                w.println();

                w.println("--- WORLDFLOW PIPELINE & SCHEDULER ---");
                w.println("base=" + gs.getTotalBaseGenCount()
                        + " feat=" + gs.getTotalFeaturesCount()
                        + " published=" + pm.totalChunksPublished.get()
                        + " inline=" + gs.totalChunksInline.get()
                        + " guardsBlocked=" + gs.getGuardsBlockedCount()
                        + " baseHalo=" + Math.max(0L, gs.getTotalBaseGenCount() - gs.getTotalFeaturesCount()));
                w.println("memoryBudget softBackpressure=" + MemoryBudget.softBackpressure()
                        + " parkedFeaturesDone=" + MemoryBudget.getParkedFeaturesDone());
                if (sp == null) {
                    w.println("workerPool=shutdown serialFallback=" + StageExecutors.INSTANCE.serialFallbackTasks.get());
                } else {
                    w.println("workerPool shards=" + sp.getShardCount()
                            + " lightLane=" + sp.lightLanePopCount.get()
                            + " baseLane=" + sp.baseLanePopCount.get()
                            + " fastLane=" + sp.fastLanePopCount.get()
                            + " local=" + sp.localPopCount.get()
                            + " steal=" + sp.stealCount.get()
                            + " park=" + sp.parkCount.get()
                            + " wake=" + sp.wakeCount.get()
                            + " waitMaxMs=" + fmt(sp.maxTaskWaitNanos.get() / 1_000_000.0)
                            + " wakeContendMs=" + fmt(sp.wakeLockContendNanos.get() / 1_000_000.0)
                            + " serialFallback=" + StageExecutors.INSTANCE.serialFallbackTasks.get());
                }
                w.println("rlock acq=" + rl.totalAcquires
                        + " imm=" + rl.immediateAcquires
                        + " cont=" + rl.contendedAcquires
                        + " rel=" + rl.totalReleases
                        + " waitMaxMs=" + fmt(rl.maxWaitNanos / 1_000_000.0)
                        + " holdAvgMs=" + fmt(rl.totalReleases > 0 ? rl.totalHoldNanos / 1_000_000.0 / rl.totalReleases : 0.0)
                        + " holdMaxMs=" + fmt(rl.maxHoldNanos / 1_000_000.0));
                w.println();

                w.println("--- DYNAMIC TREES, RYOW & SNOW ---");
                w.println(DtForensics.snapshot());
                w.println();

                w.println("--- CASCADE BLOCK BUFFER ---");
                w.println("totalCascadesPrevented=" + cb.totalCascadesPrevented.get()
                        + " totalBlocksStaged=" + cb.totalBlocksStaged.get()
                        + " totalBlocksFlushed=" + cb.totalBlocksFlushed.get()
                        + " totalEntitiesStaged=" + cb.totalEntitiesStaged.get()
                        + " totalEntitiesFlushed=" + cb.totalEntitiesFlushed.get());
                w.println("pendingBlocks=" + cb.getCurrentlyStagedCount()
                        + " pendingEntities=" + cb.stagedEntityCount()
                        + " pendingTicks=" + cb.stagedTickCount()
                        + " pendingTes=" + cb.stagedTileEntityCount()
                        + " structNbtPending=" + StructureNbtStager.pending());
                w.println("topSources=" + cb.getTopSourcesSnapshot(10));
                w.println();

                w.println("--- PUBLISH, PACING & PACKETS ---");
                long pt = pm.pubTickCount.get();
                long dc = pm.diskCheckCount.get();
                long pkb = AsyncChunkPacketBuilder.BUILT_COUNT.get();
                w.println(pm.snapshotPaceMetrics());
                w.println("pubTick count=" + pt
                        + " avgMs=" + fmt(pt > 0 ? pm.pubTickNanos.get() / 1_000_000.0 / pt : 0.0)
                        + " maxMs=" + fmt(pm.pubTickMaxNanos.get() / 1_000_000.0)
                        + " maxPubMs=" + fmt(pm.maxPubNanos.get() / 1_000_000.0)
                        + " maxPktsTick=" + pm.maxPacketsPerTick.get()
                        + " lateStg=" + pm.lateStagedTotal.get()
                        + " lightResend=" + pm.lightResendPackets.get()
                        + " preSendLight=" + pm.preSendLightApplied.get());
                w.println("teOrphanRemoved=" + pm.teOrphanRemoved.get()
                        + " teHygScans=" + pm.teHygieneScanCount.get()
                        + " teHygMs=" + fmt(pm.teHygieneScanNanos.get() / 1_000_000.0)
                        + " teHygRemoved=" + pm.teHygieneRemoved.get()
                        + " lastLoadedTe=" + pm.lastLoadedTeCount
                        + " pendingLight=" + pm.getPendingLightCount()
                        + " pendingUnload=" + pm.getPendingUnloadCount());
                w.println("diskChk n=" + dc
                        + " avgMs=" + fmt(dc > 0 ? pm.diskCheckNanos.get() / 1_000_000.0 / dc : 0.0)
                        + " maxMs=" + fmt(pm.diskCheckMaxNanos.get() / 1_000_000.0));
                w.println("asyncPkt built=" + pkb
                        + " sent=" + AsyncChunkPacketBuilder.SENT_COUNT.get()
                        + " fail=" + AsyncChunkPacketBuilder.FAILED_COUNT.get()
                        + " fbNull=" + AsyncChunkPacketBuilder.FALLBACK_NULL_COUNT.get()
                        + " fbLate=" + AsyncChunkPacketBuilder.FALLBACK_LATE_STAGED_COUNT.get()
                        + " avgMs=" + fmt(pkb > 0 ? AsyncChunkPacketBuilder.TOTAL_BUILD_NANOS.get() / 1_000_000.0 / pkb : 0.0)
                        + " maxMs=" + fmt(AsyncChunkPacketBuilder.MAX_BUILD_NANOS.get() / 1_000_000.0));
                w.println();

                w.println("--- LIGHTING ---");
                long lp = AlfheimThreadLocalLight.LIGHT_PASS_COUNT.get();
                w.println("alfheim pass=" + lp
                        + " avgMs=" + fmt(lp > 0 ? AlfheimThreadLocalLight.LIGHT_PASS_NANOS.get() / 1_000_000.0 / lp : 0.0)
                        + " maxMs=" + fmt(AlfheimThreadLocalLight.LIGHT_MAX_PASS_NANOS.get() / 1_000_000.0)
                        + " popTrue=" + AlfheimThreadLocalLight.LIGHT_POPULATED_TRUE.get()
                        + " popFalse=" + AlfheimThreadLocalLight.LIGHT_POPULATED_FALSE.get()
                        + " fbMain=" + AlfheimThreadLocalLight.LIGHT_FALLBACK_MAIN.get()
                        + " err=" + AlfheimThreadLocalLight.LIGHT_ERROR_COUNT.get()
                        + " pktSkip=" + AlfheimThreadLocalLight.LIGHT_PACKET_SKIP_COUNT.get()
                        + " onLoadSkip=" + AlfheimThreadLocalLight.LIGHT_ONLOAD_SKIP_COUNT.get()
                        + " extDeltas=" + AlfheimThreadLocalLight.LIGHT_EXT_DELTAS_QUEUED.get());
                w.println("flatLight chunks=" + FlatLightPropagator.PROPAGATED_CHUNKS.get()
                        + " nodes=" + FlatLightPropagator.PROPAGATED_NODES.get()
                        + " sectionNotifies=" + FlatLightPropagator.SECTION_NOTIFIES.get()
                        + " budgetExhausted=" + FlatLightPropagator.BUDGET_EXHAUSTED.get());
                w.println();

                w.println("--- COMPAT SUBSYSTEMS ---");
                w.println("aether=" + AetherMetrics.snapshot());
                long bn = BetterNetherMetrics.BN_CALLS.get();
                w.println("betternether calls=" + bn
                        + " avgMs=" + fmt(bn > 0 ? BetterNetherMetrics.BN_NANOS.get() / 1_000_000.0 / bn : 0.0)
                        + " lockWaitMs=" + fmt(BetterNetherMetrics.BN_LOCK_WAIT_NANOS.get() / 1_000_000.0));
                w.println("topModGen=" + gs.getTopModGenSnapshot(20));
                Map<String, Long> ser = gs.getSerializedGeneratorCountsSnapshot();
                if (!ser.isEmpty()) {
                    List<Map.Entry<String, Long>> list = new ArrayList<>(ser.entrySet());
                    list.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
                    StringBuilder sb = new StringBuilder();
                    int lim = Math.min(15, list.size());
                    for (int i = 0; i < lim; i++) {
                        if (i > 0) sb.append(" | ");
                        sb.append(list.get(i).getKey()).append('=').append(list.get(i).getValue());
                    }
                    w.println("serializedGenerators=" + sb);
                } else {
                    w.println("serializedGenerators=none");
                }
                w.println();

                w.println("--- OTG-FLOW ---");
                w.println("BO4Plot=" + safeStaticMethod("com.pg85.otg.customobjects.structures.bo4.CustomStructurePlotter", "snapshotMetrics"));
                w.println("CustomObjects=" + safeStaticMethod("com.pg85.otg.customobjects.CustomObjectCollection", "snapshotMetrics"));
                w.println("TreeGen=" + safeStaticMethod("com.pg85.otg.generator.resource.TreeGen", "snapshotTreeMetrics"));
                w.println("OTGPhaseMs before=" + fmt(OTGPhaseProfiler.avgMs(0))
                        + " bo4=" + fmt(OTGPhaseProfiler.avgMs(1))
                        + " after=" + fmt(OTGPhaseProfiler.avgMs(2))
                        + " struct=" + fmt(OTGPhaseProfiler.avgMs(3))
                        + " doPop=" + fmt(OTGPhaseProfiler.avgMs(4))
                        + " prePop=" + fmt(OTGPhaseProfiler.avgMs(5))
                        + " events=" + fmt(OTGPhaseProfiler.avgMs(6)));
                w.println("OTGTopResources=" + OTGPhaseProfiler.topResources(10));
                w.println();

                w.println("--- CHUNKFLOW ---");
                if (cf != null) {
                    double ratio = cf[6] > 0 ? (100.0 * cf[7] / cf[6]) : 0.0;
                    w.println("zlib decomp=" + cf[0] + " comp=" + cf[1] + " reuses=" + cf[2]);
                    w.println("save submitted=" + cf[3] + " completed=" + cf[4] + " pending=" + cf[5]
                            + " pendingSaveHits=" + cf[12]);
                    w.println("saveBytes raw=" + cf[6] + " comp=" + cf[7] + " ratioPct=" + fmt(ratio));
                    w.println("saveMs copy=" + fmt(cf[8] / 1_000_000.0)
                            + " comp=" + fmt(cf[9] / 1_000_000.0)
                            + " write=" + fmt(cf[10] / 1_000_000.0)
                            + " max=" + fmt(cf[11] / 1_000_000.0));
                    w.println("region trims=" + cf[13] + " cacheSize=" + cf[14]);
                } else {
                    w.println("ChunkFlowMetrics=n/a");
                }
                w.println("directional=" + readDirectionalChunkStats());
                w.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String fmt(double d) {
        return String.format(Locale.ROOT, "%.3f", d);
    }
}
