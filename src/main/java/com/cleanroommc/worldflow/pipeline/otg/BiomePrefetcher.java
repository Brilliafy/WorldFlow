package com.cleanroommc.worldflow.pipeline.otg;

import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;

/**
 * Biome pre-priming now runs as part of the unified worker stage (Stage 0); the old
 * 2-thread MIN_PRIORITY pool has been removed to avoid oversubscription/cache fights.
 */
public final class BiomePrefetcher {
    private BiomePrefetcher() {
    }

    public static boolean isEnabled() {
        return false;
    }

    public static void ensureStarted(WorldServer world) {
    }

    public static void submitAround(int chunkX, int chunkZ) {
    }

    public static void start(WorldServer world) {
    }

    public static void submit(ChunkPos pos) {
    }

    public static void stop() {
    }
}
