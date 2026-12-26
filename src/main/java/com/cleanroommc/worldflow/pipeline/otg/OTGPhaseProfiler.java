package com.cleanroommc.worldflow.pipeline.otg;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/** OTG population phase timings (resources-before, BO4 spawn, resources-after). */
public final class OTGPhaseProfiler {
    public static final AtomicLongArray NANOS = new AtomicLongArray(8);
    public static final AtomicLongArray CALLS = new AtomicLongArray(8);
    private static final ThreadLocal<long[]> START = ThreadLocal.withInitial(() -> new long[8]);
    private static final ThreadLocal<long[]> LAST_DUR = ThreadLocal.withInitial(() -> new long[8]);

    private OTGPhaseProfiler() {
    }

    public static void start(int i) {
        START.get()[i] = System.nanoTime();
    }

    public static void end(int i) {
        long s = START.get()[i];
        if (s != 0L) {
            long dur = System.nanoTime() - s;
            NANOS.addAndGet(i, dur);
            CALLS.incrementAndGet(i);
            LAST_DUR.get()[i] += dur;
            START.get()[i] = 0L;
        }
    }

    public static void resetLastChunk() {
        long[] arr = LAST_DUR.get();
        java.util.Arrays.fill(arr, 0L);
    }

    public static long lastNanos(int i) {
        return LAST_DUR.get()[i];
    }

    public static final class ResourceSlot {
        public final LongAdder nanos = new LongAdder();
        public final LongAdder calls = new LongAdder();
    }

    public static final ConcurrentHashMap<String, ResourceSlot> RESOURCE = new ConcurrentHashMap<>();

    public static void recordResource(String name, long nanos) {
        if (name == null) return;
        ResourceSlot slot = RESOURCE.computeIfAbsent(name, k -> new ResourceSlot());
        slot.nanos.add(nanos);
        slot.calls.increment();
    }

    public static String topResources(int n) {
        return RESOURCE.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().nanos.sum(), a.getValue().nanos.sum()))
                .limit(n)
                .map(e -> e.getKey() + "=" + (e.getValue().nanos.sum() / 1_000_000L)
                        + "ms/" + e.getValue().calls.sum())
                .collect(java.util.stream.Collectors.joining(", "));
    }

    public static double avgMs(int i) {
        long calls = CALLS.get(i);
        return calls == 0 ? 0.0 : (NANOS.get(i) / 1_000_000.0) / calls;
    }
}
