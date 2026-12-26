package com.cleanroommc.worldflow.pipeline.util;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;

import java.util.Random;

/**
 * Deterministic per-worker replacement for {@code Math.random()} inside patched third-party
 * worldgen mods (e.g. RoguelikeDungeons). Seeded per chunk from {@code (worldSeed, cx, cz)}
 * when inside a worker context, falling back to {@link Math#random()} outside worldgen.
 */
public final class StrictModRandom {

    private static final ThreadLocal<Random> WORKER_RAND = ThreadLocal.withInitial(Random::new);

    private StrictModRandom() {
    }

    public static void seedForChunk(long worldSeed, int cx, int cz) {
        WORKER_RAND.get().setSeed(ThreadLocalWorldRandom.modMathSeed(worldSeed, cx, cz));
    }

    public static double nextDouble() {
        if (ThreadLocalWorldView.isGenerating()) {
            return WORKER_RAND.get().nextDouble();
        }
        return Math.random();
    }

    public static int nextInt(int bound) {
        if (ThreadLocalWorldView.isGenerating()) {
            return WORKER_RAND.get().nextInt(bound);
        }
        return (int) (Math.random() * bound);
    }
}
