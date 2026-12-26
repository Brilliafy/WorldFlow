package com.cleanroommc.worldflow.pipeline.stride;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.pipeline.GenerationPriority;
import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import com.cleanroommc.worldflow.pipeline.ChunkStatus;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 9-Phase Spatial Stride Scheduler.
 *
 * Partitions chunks by (x mod 3, z mod 3) into 9 colors. For any two chunks in the
 * same color, |x1 - x2| >= 3 OR |z1 - z2| >= 3, so their 3x3 write stencils are
 * mathematically disjoint. Phases are ordered 0..8 without global join barriers.
 */
public class SpatialStrideScheduler {

    public static final SpatialStrideScheduler INSTANCE = new SpatialStrideScheduler();

    public static final int PHASE_COUNT = 9;

    public static int computePhase(int x, int z) {
        return Math.floorMod(x, 3) * 3 + Math.floorMod(z, 3);
    }

    public static class StrideChunkEntry {
        public final int x;
        public final int z;
        public final int phase;
        public volatile CompletableFuture<Chunk> future;

        public StrideChunkEntry(int x, int z, int phase, CompletableFuture<Chunk> future) {
            this.x = x;
            this.z = z;
            this.phase = phase;
            this.future = future;
        }
    }

    /**
     * Dispatches area generation using 4-phase spatial stride scheduling.
     */
    public List<StrideChunkEntry> scheduleArea(WorldServer world, int centerX, int centerZ, int radius) {
        int minX = centerX - radius;
        int maxX = centerX + radius;
        int minZ = centerZ - radius;
        int maxZ = centerZ + radius;

        List<net.minecraft.util.math.ChunkPos> targets = new ArrayList<>();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                targets.add(new net.minecraft.util.math.ChunkPos(x, z));
            }
        }
        GenerationScheduler.getInstance().registerBatchTargets(world, targets);

        // Stage 1: Pre-prime halo CARVERS only for the 1-chunk border ring. Interior
        // FULL targets go through the bounded phase-ordered admission queue so the
        // in-flight window can never be bypassed/overfilled during submission.
        for (int x = minX - 1; x <= maxX + 1; x++) {
            for (int z = minZ - 1; z <= maxZ + 1; z++) {
                if (x >= minX && x <= maxX && z >= minZ && z <= maxZ) {
                    continue;
                }
                GenerationScheduler.getInstance().requestCarversChunk(world, x, z);
            }
        }

        @SuppressWarnings("unchecked")
        List<StrideChunkEntry>[] phases = new List[PHASE_COUNT];
        for (int i = 0; i < PHASE_COUNT; i++) {
            phases[i] = new ArrayList<>();
        }
        List<StrideChunkEntry> allEntries = new ArrayList<>();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int phaseIndex = computePhase(x, z);
                StrideChunkEntry entry = new StrideChunkEntry(x, z, phaseIndex, null);
                phases[phaseIndex].add(entry);
                allEntries.add(entry);
            }
        }

        // Submit phases in order; GenerationScheduler enforces local phase dependency edges
        // without draining all workers at global allOf().join() barriers.
        for (int p = 0; p < PHASE_COUNT; p++) {
            for (StrideChunkEntry entry : phases[p]) {
                entry.future = GenerationScheduler.getInstance().requestChunk(
                        world, entry.x, entry.z, ChunkStatus.FULL, GenerationPriority.IMMEDIATE);
            }
        }
        return allEntries;
    }
}
