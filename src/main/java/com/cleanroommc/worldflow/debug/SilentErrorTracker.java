package com.cleanroommc.worldflow.debug;

import com.cleanroommc.worldflow.WorldFlow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free tracker for otherwise-silent {@code catch (Throwable ignored)} sites.
 * Always increments a per-site counter and logs the first {@value #MAX_STACK_LOGS_PER_SITE}
 * occurrences with full exception details so hidden bugs can never vanish silently.
 */
public final class SilentErrorTracker {

    private static final int MAX_STACK_LOGS_PER_SITE = 3;
    private static final ConcurrentHashMap<String, AtomicLong> COUNTS = new ConcurrentHashMap<>();
    private static final AtomicLong TOTAL = new AtomicLong();

    private SilentErrorTracker() {}

    public static void record(String site, Throwable t) {
        if (site == null || t == null) {
            return;
        }
        try {
            TOTAL.incrementAndGet();
            long n = COUNTS.computeIfAbsent(site, k -> new AtomicLong()).incrementAndGet();
            if (n <= MAX_STACK_LOGS_PER_SITE) {
                WorldFlow.LOGGER.warn("[WF-SILENT-ERR] site={} count={} err={}", site, n, t.toString(), t);
                WorldFlowTrace.log("SILENT_ERROR", "site", site, "count", n, "err", t);
            }
        } catch (Throwable ignored) {
        }
    }

    public static long totalCount() {
        return TOTAL.get();
    }

    public static String snapshot() {
        if (COUNTS.isEmpty()) {
            return "none";
        }
        List<Map.Entry<String, AtomicLong>> list = new ArrayList<>(COUNTS.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()));
        StringBuilder sb = new StringBuilder();
        int lim = Math.min(12, list.size());
        for (int i = 0; i < lim; i++) {
            if (i > 0) sb.append(" | ");
            sb.append(list.get(i).getKey()).append('=').append(list.get(i).getValue().get());
        }
        return sb.toString();
    }

    public static void reset() {
        COUNTS.clear();
        TOTAL.set(0L);
    }
}
