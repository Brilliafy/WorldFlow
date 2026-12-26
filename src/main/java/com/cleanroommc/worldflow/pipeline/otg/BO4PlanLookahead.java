package com.cleanroommc.worldflow.pipeline.otg;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;
import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import com.cleanroommc.worldflow.pipeline.ProtoChunk;
import com.cleanroommc.worldflow.pipeline.SerializedLanePool;
import com.cleanroommc.worldflow.pipeline.StatusHolder;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import com.pg85.otg.forge.world.ForgeWorld;
import com.pg85.otg.util.ChunkCoordinate;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.WeakHashMap;


/**
 * Single-writer canonical BO4 structure planner lane. Runs on the shared worker pool via
 * SerializedLanePool's coordinate-ordered actor lane, so plotting never blocks a feature worker
 * on PLOT_LOCKS and workers never wait on future.get().
 */
public final class BO4PlanLookahead {
    private static volatile java.lang.reflect.Method planChunkMethod;
    private static volatile boolean planMethodResolved;

    /** Per-world request-order gate: planner tasks run strictly in planOrder sequence. */
    private static final class PlanGate {
        long nextOrder = 1L;
        final TreeMap<Long, Runnable> pending = new TreeMap<>();
        final TreeSet<Long> skipped = new TreeSet<>();
        boolean draining = false;
    }

    private static final WeakHashMap<WorldServer, PlanGate> PLAN_GATES = new WeakHashMap<>();

    private static PlanGate gateFor(WorldServer world) {
        synchronized (PLAN_GATES) {
            return PLAN_GATES.computeIfAbsent(world, w -> new PlanGate());
        }
    }

    public static void clearWorldCaches() {
        synchronized (PLAN_GATES) {
            PLAN_GATES.clear();
        }
    }

    private BO4PlanLookahead() {
    }

    private static void planChunk(com.pg85.otg.customobjects.structures.CustomStructureCache cache,
            ChunkCoordinate coord, ForgeWorld fw) throws Exception {
        java.lang.reflect.Method m = planChunkMethod;
        if (!planMethodResolved) {
            synchronized (BO4PlanLookahead.class) {
                if (!planMethodResolved) {
                    planMethodResolved = true;
                    try {
                        planChunkMethod = cache.getClass().getMethod("planBo4ChunkDeterministic", ChunkCoordinate.class);
                        m = planChunkMethod;
                    } catch (NoSuchMethodException ignored) {
                    }
                }
            }
        }
        if (m != null) {
            m.invoke(cache, coord);
        }
    }

    public static boolean shouldPlan(WorldServer world) {
        // DETERMINISTIC_PARALLEL: ObjectSpawner plots coordinate-seeded BO4s directly inside
        // the parallel FEATURES stage (with CustomStructurePlotter's tiny plotWriteMonitor
        // and lock-free fast path), eliminating the single-writer global PlanGate bottleneck.
        return false;
    }

    public static void submit(StatusHolder holder) {
        if (holder == null) return;
        final WorldServer world = holder.getWorld();
        final ChunkPos pos = holder.getPos();
        final ProtoChunk proto = holder.getProtoChunk();
        final ProtoChunk[] neighbourhood = holder.getFeatureNeighbourhood();
        final long order = holder.getPlanOrder();
        final String lane = "otg-bo4-planner:" + System.identityHashCode(world);
        if (order <= 0L) {
            SerializedLanePool.INSTANCE.execute(lane, pos.x, pos.z, () -> runPlan(holder, world, pos, proto, neighbourhood));
            return;
        }
        final PlanGate gate = gateFor(world);
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PLAN_SUBMIT", "x", pos.x, "z", pos.z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(), "planOrder", order);
        boolean schedule;
        synchronized (gate) {
            gate.pending.put(order, () -> runPlan(holder, world, pos, proto, neighbourhood));
            schedule = !gate.draining && gate.nextOrder == order;
            if (schedule) gate.draining = true;
        }
        if (schedule) {
            SerializedLanePool.INSTANCE.execute(lane, pos.x, pos.z, () -> drainGate(gate, lane));
        }
    }

    /** Advance/cancel a planned order that will never submit a planner task. */
    public static void cancelPlan(StatusHolder holder) {
        if (holder == null) return;
        long order = holder.getPlanOrder();
        WorldServer world = holder.getWorld();
        if (order <= 0L || world == null) return;
        final PlanGate gate = gateFor(world);
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PLAN_CANCEL", "x", holder.getPos().x, "z", holder.getPos().z,
                "orderSeq", holder.getOrderSeq(), "planOrder", order);
        boolean schedule = false;
        final String lane = "otg-bo4-planner:" + System.identityHashCode(world);
        synchronized (gate) {
            if (order < gate.nextOrder) return;
            gate.pending.remove(order);
            if (order == gate.nextOrder) {
                gate.nextOrder++;
                if (!gate.draining && gate.pending.containsKey(gate.nextOrder)) {
                    gate.draining = true;
                    schedule = true;
                }
            } else {
                gate.skipped.add(order);
            }
        }
        if (schedule) {
            SerializedLanePool.INSTANCE.execute(lane, 0, 0, () -> drainGate(gate, lane));
        }
    }

    private static void drainGate(PlanGate gate, String lane) {
        while (true) {
            Runnable task;
            synchronized (gate) {
                while (true) {
                    if (gate.skipped.remove(gate.nextOrder)) {
                        gate.nextOrder++;
                        continue;
                    }
                    task = gate.pending.remove(gate.nextOrder);
                    if (task == null) {
                        gate.draining = false;
                        return;
                    }
                    gate.nextOrder++;
                    break;
                }
            }
            try {
                task.run();
            } catch (Throwable t) {
                WorldFlow.LOGGER.error("[WorldFlow] BO4 planner gate task failed", t);
            }
        }
    }

    private static void runPlan(StatusHolder holder, WorldServer world, ChunkPos pos, ProtoChunk proto,
            ProtoChunk[] neighbourhood) {
        if (holder.isDone() || holder.isAbandoned()) {
            holder.setPlanDone();
            GenerationScheduler.getInstance().onPlanReady(holder);
            return;
        }
        long start = System.nanoTime();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PLAN_START", "x", pos.x, "z", pos.z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(), "planOrder", holder.getPlanOrder());
        ThreadLocalWorldView.enter(world, pos, proto, "BO4Planner", holder.getOrderSeq());
        try {
            if (neighbourhood != null) {
                ThreadLocalWorldView.attachStencil(neighbourhood);
            }
            ForgeWorld forgeWorld = OTGCompatBridge.getForgeWorld(world);
            if (forgeWorld != null && forgeWorld.isBo4Enabled()) {
                com.pg85.otg.customobjects.structures.CustomStructureCache cache = forgeWorld.getStructureCache();
                if (cache != null) {
                    planChunk(cache, ChunkCoordinate.fromChunkCoords(pos.x, pos.z), forgeWorld);
                }
            }
        } catch (Throwable t) {
            WorldFlow.LOGGER.warn("[WorldFlow] BO4 planner failed for chunk [{}, {}]; continuing with existing plots",
                    pos.x, pos.z, t);
        } finally {
            ThreadLocalWorldView.exit();
            OTGStructureService.TOTAL_WORK_NANOS.addAndGet(System.nanoTime() - start);
            OTGStructureService.CALL_COUNT.incrementAndGet();
        }
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PLAN_END", "x", pos.x, "z", pos.z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(), "planOrder", holder.getPlanOrder(),
                "durationNs", System.nanoTime() - start);
        holder.setPlanDone();
        GenerationScheduler.getInstance().onPlanReady(holder);
    }
}
