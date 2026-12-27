package com.cleanroommc.worldflow.pipeline;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Dedicated non-blocking execution domains (Moonrise/C2ME model).
 *
 * <ul>
 *   <li>{@link GenerationWorkerPool} — primary parallel compute pool (scales 1..256 cores)
 *       running BASE, CARVERS, FEATURES, and LIGHT with priority ordering (LIGHT &gt; PLAYER &gt; PREGEN).</li>
 *   <li>{@code serialFallbackLane} — single dedicated daemon thread {@code WorldFlow-Serial-0}
 *       reserved STRICTLY for unaudited/unpatchable {@code IWorldGenerator.generate()} calls.
 *       It never shares the compute pool queue and never wraps OTG, terrain, lighting, or
 *       parallel-shimmed RLCraft mods.</li>
 * </ul>
 */
public final class StageExecutors {

    public static final StageExecutors INSTANCE = new StageExecutors();

    /** Priority boost so completed FEATURES advance immediately through LIGHT & publish. */
    public static final int PRIORITY_LIGHT_BOOST = 25000;
    /** Priority boost for CARVERS halo dependencies blocking a waiting FULL chunk. */
    public static final int PRIORITY_DEP_BOOST = 15000;

    private volatile ExecutorService serialFallback;
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    public final AtomicLong serialFallbackTasks = new AtomicLong();

    private StageExecutors() {
    }

    public synchronized void init() {
        if (this.initialized.compareAndSet(false, true)) {
            this.serialFallback = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "WorldFlow-Serial-0");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });
        }
    }

    public void executeBase(int priority, Runnable task) {
        GenerationWorkerPool.getInstance().executeBaseGen(task, priority);
    }

    public void executeFeature(int priority, Runnable task) {
        GenerationWorkerPool.getInstance().executeFeatures(task, priority);
    }

    public void executeLight(int priority, Runnable task) {
        GenerationWorkerPool.getInstance().executeLightLane(task, priority + PRIORITY_LIGHT_BOOST);
    }

    public void executeLight(StatusHolder holder, int priority, Runnable task) {
        GenerationWorkerPool.getInstance().executeLightLane(holder, task, priority + PRIORITY_LIGHT_BOOST);
    }

    public void executeSerialFallback(Runnable task) {
        if (task == null) return;
        if (!this.initialized.get()) {
            init();
        }
        ExecutorService exec = this.serialFallback;
        if (exec != null && !exec.isShutdown()) {
            this.serialFallbackTasks.incrementAndGet();
            exec.execute(task);
        }
    }

    public synchronized void shutdown() {
        ExecutorService exec = this.serialFallback;
        this.serialFallback = null;
        this.initialized.set(false);
        if (exec != null) {
            exec.shutdownNow();
        }
    }
}
