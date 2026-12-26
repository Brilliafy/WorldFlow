package com.cleanroommc.worldflow.pipeline.otg;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ZGC-aware heap and GC-pressure governor with hysteresis: soft backpressure pauses new
 * Stage-0 admissions only (never blocks barrier-closing promotions).
 */
public final class MemoryBudget {
    private static final double HIGH_WATERMARK = 0.80d;
    private static final double LOW_WATERMARK = 0.68d;
    private static final double GC_HIGH_RATIO = 0.12d;
    private static final double GC_LOW_RATIO = 0.06d;
    private static volatile boolean backpressure = false;
    private static volatile long lastSampleNanos = 0L;
    private static long lastGcTimeMs = 0L;
    private static double gcTimeRatioEma = 0.0d;
    private static final Object SAMPLE_LOCK = new Object();
    private static final List<GarbageCollectorMXBean> PAUSE_GC_BEANS = selectPauseGcBeans();
    private static final AtomicInteger PARKED_FEATURES_DONE = new AtomicInteger(0);

    private MemoryBudget() {
    }

    private static List<GarbageCollectorMXBean> selectPauseGcBeans() {
        List<GarbageCollectorMXBean> all = ManagementFactory.getGarbageCollectorMXBeans();
        java.util.ArrayList<GarbageCollectorMXBean> pauses = new java.util.ArrayList<>(all.size());
        for (int i = 0; i < all.size(); i++) {
            GarbageCollectorMXBean bean = all.get(i);
            String name = bean.getName();
            // Exclude concurrent GC cycle beans (e.g. "ZGC Cycles"), which sum CPU time across
            // background GC threads and falsely trigger backpressure during healthy operation.
            if (name != null && name.toLowerCase(java.util.Locale.ROOT).contains("cycles")) {
                continue;
            }
            pauses.add(bean);
        }
        return pauses.isEmpty() ? all : pauses;
    }

    public static void setParkedFeaturesDone(int count) {
        PARKED_FEATURES_DONE.set(Math.max(0, count));
    }

    public static int getParkedFeaturesDone() {
        return PARKED_FEATURES_DONE.get();
    }

    private static long totalGcTimeMs() {
        long sum = 0L;
        for (int i = 0; i < PAUSE_GC_BEANS.size(); i++) {
            long t = PAUSE_GC_BEANS.get(i).getCollectionTime();
            if (t > 0L) {
                sum += t;
            }
        }
        return sum;
    }

    private static void sample() {
        long now = System.nanoTime();
        if (now - lastSampleNanos < 50_000_000L) {
            return;
        }
        synchronized (SAMPLE_LOCK) {
            now = System.nanoTime();
            long elapsedNanos = now - lastSampleNanos;
            if (elapsedNanos < 50_000_000L) {
                return;
            }
            boolean first = (lastSampleNanos == 0L);
            lastSampleNanos = now;
            Runtime rt = Runtime.getRuntime();
            long max = Math.max(1L, rt.maxMemory());
            long used = rt.totalMemory() - rt.freeMemory();
            double heapRatio = (double) used / (double) max;

            long gcNow = totalGcTimeMs();
            if (!first && elapsedNanos > 0L) {
                double deltaGcMs = Math.max(0L, gcNow - lastGcTimeMs);
                double wallMs = elapsedNanos / 1_000_000.0d;
                double instRatio = Math.min(1.0d, deltaGcMs / Math.max(1.0d, wallMs));
                gcTimeRatioEma = gcTimeRatioEma * 0.7d + instRatio * 0.3d;
            }
            lastGcTimeMs = gcNow;

            if (heapRatio >= HIGH_WATERMARK || gcTimeRatioEma >= GC_HIGH_RATIO) {
                backpressure = true;
            } else if (heapRatio <= LOW_WATERMARK && gcTimeRatioEma <= GC_LOW_RATIO) {
                backpressure = false;
            }
        }
    }

    public static boolean softBackpressure() {
        sample();
        return backpressure;
    }

    public static int adaptiveWindow(int baseWindow) {
        sample();
        if (!backpressure) {
            return baseWindow;
        }
        return Math.max(8, (int) Math.floor(baseWindow * 0.5d));
    }

    public static int carverHaloCap(int workerCount) {
        return Math.max(32, Math.min(512, workerCount * 6));
    }
}
