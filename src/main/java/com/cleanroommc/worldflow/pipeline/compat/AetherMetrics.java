package com.cleanroommc.worldflow.pipeline.compat;

import java.util.concurrent.atomic.AtomicLong;

/** Lock-free timing counters for Aether {@code ChunkProviderAether.generateChunk}. */
public final class AetherMetrics {

    public static final AtomicLong CALLS = new AtomicLong();
    public static final AtomicLong BLOCKS_NANOS = new AtomicLong();
    public static final AtomicLong SURFACE_NANOS = new AtomicLong();
    public static final AtomicLong MAPGEN_NANOS = new AtomicLong();

    public static String snapshot() {
        long n = CALLS.get();
        if (n == 0L) {
            return "";
        }
        return String.format(java.util.Locale.ROOT,
                "Aether: n=%d blocks=%.1fms surf=%.1fms mapgen=%.1fms",
                n,
                BLOCKS_NANOS.get() / 1_000_000.0 / n,
                SURFACE_NANOS.get() / 1_000_000.0 / n,
                MAPGEN_NANOS.get() / 1_000_000.0 / n);
    }

    private AetherMetrics() {
    }
}
