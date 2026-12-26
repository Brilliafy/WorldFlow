package com.cleanroommc.worldflow.pipeline.otg;

/** Heap-proportional cache sizing; avoids full-clear cliffs on small or large heaps. */
public final class CacheBudget {
    private CacheBudget() {
    }

    public static long maxMemoryMb() {
        return Math.max(1L, Runtime.getRuntime().maxMemory() / (1024L * 1024L));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    public static int unloadedChunkCacheMax() {
        return clamp((int) (maxMemoryMb() * 0.65d), 1024, 16384);
    }

    public static int biomeArrayCacheMax() {
        return clamp((int) (maxMemoryMb() * 4d), 8192, 65536);
    }

    public static int plotterFastCacheMax() {
        return clamp((int) maxMemoryMb(), 2048, 16384);
    }

    public static int maxInFlightWindow(int workerCount) {
        int heapCap = clamp((int) (maxMemoryMb() / 6d), 64, 2048);
        int byWorkers = Math.max(32, workerCount * 9);
        return Math.min(heapCap, byWorkers);
    }
}
