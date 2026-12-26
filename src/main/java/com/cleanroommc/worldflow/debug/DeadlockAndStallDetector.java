package com.cleanroommc.worldflow.debug;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.pipeline.GenerationWorkerPool;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Off-hot-path JVM deadlock & stall stack-trace dumper.
 *
 * <p>Checks {@link ThreadMXBean#findDeadlockedThreads()} periodically (default 30s) and
 * writes targeted thread stacks + lock-owner info + live worker task ages to
 * {@code logs/worldflow-trace-<ts>/stalls.log} whenever a deadlock or 5s+ stall occurs.</p>
 */
public final class DeadlockAndStallDetector {

    private static final long DEADLOCK_CHECK_INTERVAL_MS = 30_000L;
    private static final long MIN_DUMP_INTERVAL_MS = 15_000L;
    private static final ThreadMXBean THREAD_BEAN = ManagementFactory.getThreadMXBean();

    public static final AtomicLong DEADLOCKS_FOUND = new AtomicLong();
    public static final AtomicLong STALL_DUMPS = new AtomicLong();
    public static final AtomicLong MAX_WORKER_TASK_AGE_MS = new AtomicLong();

    private static final AtomicLong LAST_DEADLOCK_CHECK_MS = new AtomicLong();
    private static final AtomicLong LAST_DUMP_MS = new AtomicLong();
    private static final Object FILE_LOCK = new Object();

    private DeadlockAndStallDetector() {}

    public static void periodicCheck() {
        long now = System.currentTimeMillis();
        long prev = LAST_DEADLOCK_CHECK_MS.get();
        if (now - prev < DEADLOCK_CHECK_INTERVAL_MS || !LAST_DEADLOCK_CHECK_MS.compareAndSet(prev, now)) {
            return;
        }
        try {
            // Update observed max live worker task age (cheap O(workers) scan every 30s).
            GenerationWorkerPool.StealingPool sp = GenerationWorkerPool.getInstance().getStealingPool();
            if (sp != null) {
                long age = sp.getMaxActiveTaskAgeMs();
                if (age > 0L) {
                    MAX_WORKER_TASK_AGE_MS.accumulateAndGet(age, Math::max);
                }
            }
            long[] deadlocked = findDeadlockedIds();
            if (deadlocked != null && deadlocked.length > 0) {
                DEADLOCKS_FOUND.incrementAndGet();
                dumpStacks("JVM_DEADLOCK", deadlocked, "deadlockedThreads=" + deadlocked.length);
            }
        } catch (Throwable t) {
            SilentErrorTracker.record("DeadlockDetector.periodicCheck", t);
        }
    }

    public static void onStallDetected(long stallDurationMs, int activeWorkers, int queueSize) {
        try {
            GenerationWorkerPool.StealingPool sp = GenerationWorkerPool.getInstance().getStealingPool();
            long maxAge = sp != null ? sp.getMaxActiveTaskAgeMs() : -1L;
            if (maxAge > 0L) {
                MAX_WORKER_TASK_AGE_MS.accumulateAndGet(maxAge, Math::max);
            }
            long[] deadlocked = findDeadlockedIds();
            if (deadlocked != null && deadlocked.length > 0) {
                DEADLOCKS_FOUND.incrementAndGet();
            }
            String reason = (deadlocked != null && deadlocked.length > 0) ? "STALL_WITH_DEADLOCK" : "STALL_5S";
            String detail = "stallMs=" + stallDurationMs + " active=" + activeWorkers
                    + " queue=" + queueSize + " maxWorkerTaskAgeMs=" + maxAge
                    + (sp != null ? (" workers=[" + sp.snapshotActiveTasks() + "]") : "");
            dumpStacks(reason, deadlocked, detail);
        } catch (Throwable t) {
            SilentErrorTracker.record("DeadlockDetector.onStallDetected", t);
        }
    }

    private static long[] findDeadlockedIds() {
        long[] ids = null;
        try {
            ids = THREAD_BEAN.findDeadlockedThreads();
        } catch (Throwable ignored) {
        }
        if (ids == null || ids.length == 0) {
            try {
                ids = THREAD_BEAN.findMonitorDeadlockedThreads();
            } catch (Throwable ignored) {
            }
        }
        return ids;
    }

    private static void dumpStacks(String reason, long[] deadlockedIds, String detail) {
        long now = System.currentTimeMillis();
        long prev = LAST_DUMP_MS.get();
        if (now - prev < MIN_DUMP_INTERVAL_MS && !"JVM_DEADLOCK".equals(reason) && !"STALL_WITH_DEADLOCK".equals(reason)) {
            return;
        }
        if (!LAST_DUMP_MS.compareAndSet(prev, now) && !"JVM_DEADLOCK".equals(reason)) {
            return;
        }
        STALL_DUMPS.incrementAndGet();
        WorldFlow.LOGGER.warn("[WF-STALL-DUMP] reason={} {}", reason, detail);
        WorldFlowTrace.log("STALL_DUMP", "reason", reason, "detail", detail);

        File dir = WorldFlowTrace.getTraceDir();
        if (dir == null) {
            return;
        }
        try {
            ThreadInfo[] infos;
            if (deadlockedIds != null && deadlockedIds.length > 0) {
                infos = THREAD_BEAN.getThreadInfo(deadlockedIds, true, true);
            } else {
                infos = THREAD_BEAN.dumpAllThreads(true, true);
            }
            synchronized (FILE_LOCK) {
                File out = new File(dir, "stalls.log");
                try (PrintWriter w = new PrintWriter(new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(out, true), StandardCharsets.UTF_8), 1 << 14), false)) {
                    w.println("============================================================");
                    w.println(new Date() + " reason=" + reason + " " + detail);
                    if (infos != null) {
                        for (ThreadInfo ti : infos) {
                            if (ti == null) continue;
                            String name = ti.getThreadName();
                            boolean interesting = (deadlockedIds != null && deadlockedIds.length > 0)
                                    || "Server thread".equals(name)
                                    || "Client thread".equals(name)
                                    || (name != null && (name.startsWith("WorldFlow-")
                                        || name.startsWith("ChunkFlow-")
                                        || name.startsWith("File IO Thread")));
                            if (!interesting) continue;
                            w.println();
                            w.print("\"" + name + "\" id=" + ti.getThreadId() + " state=" + ti.getThreadState());
                            if (ti.getLockName() != null) {
                                w.print(" waitingOn=" + ti.getLockName());
                            }
                            if (ti.getLockOwnerName() != null) {
                                w.print(" owner=\"" + ti.getLockOwnerName() + "\"(" + ti.getLockOwnerId() + ")");
                            }
                            w.println();
                            LockInfo[] locked = ti.getLockedSynchronizers();
                            if (locked != null && locked.length > 0) {
                                w.print("  lockedSync=");
                                for (int i = 0; i < locked.length; i++) {
                                    if (i > 0) w.print(", ");
                                    w.print(locked[i]);
                                }
                                w.println();
                            }
                            StackTraceElement[] st = ti.getStackTrace();
                            int lim = Math.min(st.length, 28);
                            for (int i = 0; i < lim; i++) {
                                w.println("    at " + st[i]);
                            }
                            if (st.length > lim) {
                                w.println("    ... (" + (st.length - lim) + " more)");
                            }
                        }
                    }
                    w.flush();
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
