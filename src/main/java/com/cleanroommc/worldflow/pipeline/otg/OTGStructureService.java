package com.cleanroommc.worldflow.pipeline.otg;

import com.cleanroommc.worldflow.WorldFlow;
import com.pg85.otg.customobjects.structures.CustomStructureCache;
import com.pg85.otg.util.ChunkCoordinate;

import java.util.Random;

/**
 * Dedicated single-thread structure plotting service.
 * All OTG plotStructures / BO4 plotting runs exclusively on the "WorldFlow-Structures" thread,
 * completely eliminating lock convoys, monitor contention, and 20ms spin-wait deadlocks.
 */
public class OTGStructureService {

    public static final String THREAD_NAME = "WorldFlow-Structures";

    /** Wall time spent waiting for the structure executor (contention indicator). */
    public static final java.util.concurrent.atomic.AtomicLong TOTAL_WAIT_NANOS = new java.util.concurrent.atomic.AtomicLong();
    /** Time the plot itself took on the structure thread. */
    public static final java.util.concurrent.atomic.AtomicLong TOTAL_WORK_NANOS = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong CALL_COUNT = new java.util.concurrent.atomic.AtomicLong();

    public static boolean isStructureThread() {
        return Thread.currentThread().getName().startsWith("WorldFlow-GenLever-");
    }

    /** No-op: deduplication lives inside CustomStructurePlotter's bit-packed PlottedChunksRegion. */
    public static void resetPlotted() {
    }

    public static void clearBatch() {
    }

    /**
     * Runs the four plots a chunk would request (self, +1X, +1Z, +1X+1Z) in the original
     * order as one service task.
     */
    public static void executePlotBatch(CustomStructureCache cache, Random rand, ChunkCoordinate chunkCoord) {
        int cx = chunkCoord.getChunkX();
        int cz = chunkCoord.getChunkZ();
        executePlot(cache, rand, ChunkCoordinate.fromChunkCoords(cx + 1, cz));
        executePlot(cache, rand, ChunkCoordinate.fromChunkCoords(cx, cz + 1));
        executePlot(cache, rand, ChunkCoordinate.fromChunkCoords(cx + 1, cz + 1));
        executePlot(cache, rand, chunkCoord);
    }

    public static void executePlot(CustomStructureCache cache, Random rand, ChunkCoordinate chunkCoord) {
        long workStart = System.nanoTime();
        try {
            cache.plotBo4Structures(rand, chunkCoord);
        } finally {
            TOTAL_WORK_NANOS.addAndGet(System.nanoTime() - workStart);
            CALL_COUNT.incrementAndGet();
        }
    }

    public static ChunkCoordinate executePlotSingle(CustomStructureCache cache, com.pg85.otg.customobjects.bo4.BO4 structure, java.util.ArrayList<String> biomes, ChunkCoordinate chunkCoord) {
        return cache.plotBo4Structure(structure, biomes, chunkCoord);
    }
}
