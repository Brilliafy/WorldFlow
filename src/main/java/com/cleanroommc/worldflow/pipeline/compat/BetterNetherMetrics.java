package com.cleanroommc.worldflow.pipeline.compat;

import java.util.concurrent.atomic.AtomicLong;

/** Lock-free telemetry counters for parallelized BetterNether chunk generation. */
public final class BetterNetherMetrics {

    public static final AtomicLong BN_CALLS = new AtomicLong();
    public static final AtomicLong BN_NANOS = new AtomicLong();
    public static final AtomicLong BN_LOCK_WAIT_NANOS = new AtomicLong();

    private BetterNetherMetrics() {
    }
}
