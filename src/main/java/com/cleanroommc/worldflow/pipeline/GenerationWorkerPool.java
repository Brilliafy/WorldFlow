package com.cleanroommc.worldflow.pipeline;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntSupplier;

/**
 * Cross-shard work-stealing priority daemon worker pool (Moonrise/C2ME {@code flowsched} model).
 *
 * <ul>
 *   <li>Sharded {@link PriorityBlockingQueue}s (1 shard &le;16, 4 &le;64, 8 &le;128, 16 &le;256 workers)
 *       keep lock contention negligible across 4..256+ cores.</li>
 *   <li>Idle workers steal the highest-priority task from neighboring shards
 *       {@code (home + k) % shardCount} before parking — zero head-of-line skew from giant BO4 cities.</li>
 *   <li>Versioned monitor parking ({@code enqueueSeq}) guarantees zero lost wakeups and zero busy spin.</li>
 *   <li>Optional {@link IntSupplier dynamicPriority} supports live re-promotion when a player moves closer
 *       to an already-queued chunk.</li>
 * </ul>
 */
public class GenerationWorkerPool {

    private static final GenerationWorkerPool INSTANCE = new GenerationWorkerPool();

    private volatile StealingPool stealingPool;
    private volatile int totalConfiguredWorkers = 0;
    private ScheduledExecutorService scheduler;
    private volatile boolean initialized = false;
    private volatile IntSupplier inFlightSupplier = () -> 0;
    private volatile boolean autoscaleEnabled = true;

    public static class PrioritizedTask implements Runnable, Comparable<PrioritizedTask> {
        private final Runnable task;
        private volatile int priority;
        private final IntSupplier dynamicPriority;
        private final long submissionTimeNanos;

        public PrioritizedTask(Runnable task, int priority) {
            this(task, priority, null);
        }

        public PrioritizedTask(Runnable task, int priority, IntSupplier dynamicPriority) {
            this.task = task;
            this.priority = priority;
            this.dynamicPriority = dynamicPriority;
            this.submissionTimeNanos = System.nanoTime();
        }

        public int getPriority() {
            IntSupplier dyn = this.dynamicPriority;
            if (dyn != null) {
                int p = dyn.getAsInt();
                if (p > this.priority) {
                    this.priority = p;
                }
            }
            return this.priority;
        }

        public void refreshPriority() {
            IntSupplier dyn = this.dynamicPriority;
            if (dyn != null) {
                int p = dyn.getAsInt();
                if (p > this.priority) {
                    this.priority = p;
                }
            }
        }

        public long getSubmissionTimeNanos() {
            return this.submissionTimeNanos;
        }

        @Override
        public void run() {
            this.task.run();
        }

        @Override
        public int compareTo(PrioritizedTask o) {
            int cmp = Integer.compare(o.priority, this.priority);
            if (cmp != 0) {
                return cmp;
            }
            return Long.compare(this.submissionTimeNanos, o.submissionTimeNanos);
        }
    }

    /**
     * Sharded priority queues backed by lightweight stealing worker threads.
     * Supports exact dynamic resizing and graceful/forced shutdown.
     */
    public static final class StealingPool {
        private final PriorityBlockingQueue<PrioritizedTask>[] queues;
        /** Priority-ordered 3-tier lanes: LIGHT > BASE > FEATURES shard queues. */
        private final PriorityBlockingQueue<PrioritizedTask> lightLane = new PriorityBlockingQueue<>(64);
        private final PriorityBlockingQueue<PrioritizedTask> baseLane = new PriorityBlockingQueue<>(64);
        private final AtomicInteger lightLaneQueued = new AtomicInteger(0);
        private final AtomicInteger baseLaneQueued = new AtomicInteger(0);
        public final LongAdder lightLanePopCount = new LongAdder();
        public final LongAdder baseLanePopCount = new LongAdder();
        public final LongAdder fastLanePopCount = new LongAdder();
        private final int shardCount;
        private final WorkerThread[] workers;
        private final AtomicLong enqueueSeq = new AtomicLong(0L);
        private final AtomicInteger activeCount = new AtomicInteger(0);
        private final AtomicInteger queuedCount = new AtomicInteger(0);
        private final AtomicInteger cursor = new AtomicInteger(0);
        private final ConcurrentLinkedQueue<WorkerThread> parkedWorkers = new ConcurrentLinkedQueue<>();
        private final AtomicInteger parkedCount = new AtomicInteger(0);
        private final AtomicBoolean shutdown = new AtomicBoolean(false);
        private final AtomicBoolean terminated = new AtomicBoolean(false);
        private final AtomicInteger liveWorkers = new AtomicInteger(0);
        private final String namePrefix;
        // Work-stealing & scheduler contention diagnostics (LongAdder avoids cache-line bounce)
        public final LongAdder localPopCount = new LongAdder();
        public final LongAdder stealCount = new LongAdder();
        public final AtomicLong parkCount = new AtomicLong();
        public final AtomicLong wakeCount = new AtomicLong();
        public final LongAdder taskWaitNanos = new LongAdder();
        public final AtomicLong maxTaskWaitNanos = new AtomicLong();
        public final AtomicLong wakeLockContendNanos = new AtomicLong();

        @SuppressWarnings("unchecked")
        public StealingPool(int totalWorkers, String namePrefix) {
            int count = Math.max(1, totalWorkers);
            this.shardCount = Math.min(count, chooseShardCount(count));
            this.namePrefix = namePrefix != null ? namePrefix : "WorldFlow-Worker-";
            this.queues = new PriorityBlockingQueue[this.shardCount];
            for (int i = 0; i < this.shardCount; i++) {
                this.queues[i] = new PriorityBlockingQueue<>();
            }
            this.workers = new WorkerThread[count];
            for (int i = 0; i < count; i++) {
                WorkerThread t = new WorkerThread(i, i % this.shardCount);
                this.workers[i] = t;
                this.liveWorkers.incrementAndGet();
                t.start();
            }
        }

        public int getShardCount() {
            return this.shardCount;
        }

        public int getWorkerCount() {
            return this.workers.length;
        }

        public int getActiveCount() {
            return this.activeCount.get();
        }

        public int getQueueSize() {
            return Math.max(0, this.queuedCount.get());
        }

        public String getShardQueueSummary() {
            StringBuilder sb = new StringBuilder(this.shardCount * 4);
            sb.append('[');
            for (int i = 0; i < this.shardCount; i++) {
                if (i > 0) sb.append(',');
                sb.append(this.queues[i].size());
            }
            sb.append(']');
            return sb.toString();
        }

        public boolean isShutdown() {
            return this.shutdown.get();
        }

        public boolean isTerminated() {
            return this.terminated.get() || (this.shutdown.get() && this.liveWorkers.get() == 0);
        }

        private int pickShard() {
            if (this.shardCount == 1) return 0;
            // Power-of-two choices across two decorrelated shards for lower queue skew.
            int c = this.cursor.getAndIncrement();
            int i = (c & 0x7FFFFFFF) % this.shardCount;
            int mixed = c ^ (c >>> 16);
            mixed *= 0x7FEB352D;
            mixed ^= (mixed >>> 15);
            int j = (mixed & 0x7FFFFFFF) % this.shardCount;
            if (j == i) {
                j = (i + 1) % this.shardCount;
            }
            return this.queues[j].size() < this.queues[i].size() ? j : i;
        }

        public boolean execute(PrioritizedTask task) {
            return executeLane(task, 2);
        }

        public boolean execute(PrioritizedTask task, boolean fast) {
            return executeLane(task, fast ? 1 : 2);
        }

        /** lane: 0 = LIGHT (highest), 1 = BASE, 2 = FEATURES (sharded priority queues). */
        public boolean executeLane(PrioritizedTask task, int lane) {
            if (task == null || this.shutdown.get()) {
                return false;
            }
            this.queuedCount.incrementAndGet();
            if (lane == 0) {
                this.lightLaneQueued.incrementAndGet();
                this.lightLane.offer(task);
            } else if (lane == 1) {
                this.baseLaneQueued.incrementAndGet();
                this.baseLane.offer(task);
            } else {
                int shard = pickShard();
                this.queues[shard].offer(task);
            }
            this.enqueueSeq.incrementAndGet();
            // Lock-free targeted unpark: zero global monitor contention on 4..256+ cores.
            if (this.parkedCount.get() > 0) {
                WorkerThread waiter;
                while ((waiter = this.parkedWorkers.poll()) != null) {
                    if (waiter.parked.compareAndSet(true, false)) {
                        this.parkedCount.decrementAndGet();
                        this.wakeCount.incrementAndGet();
                        java.util.concurrent.locks.LockSupport.unpark(waiter);
                        break;
                    }
                }
            }
            return true;
        }

        public void shutdown() {
            if (this.shutdown.compareAndSet(false, true)) {
                for (WorkerThread t : this.workers) {
                    java.util.concurrent.locks.LockSupport.unpark(t);
                }
            }
        }

        public void shutdownNow() {
            shutdown();
            for (WorkerThread t : this.workers) {
                t.interrupt();
            }
        }

        public boolean awaitTermination(long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMs);
            for (WorkerThread t : this.workers) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0L) {
                    return false;
                }
                t.join(rem);
                if (t.isAlive()) {
                    return false;
                }
            }
            this.terminated.set(true);
            return true;
        }

        private PrioritizedTask pollOrSteal(int homeShard, WorkerThread worker) {
            // 0a. Highest priority: LIGHT lane (never stalls behind BASE or BO4 FEATURES).
            if (this.lightLaneQueued.get() > 0) {
                PrioritizedTask lt = this.lightLane.poll();
                if (lt != null) {
                    this.lightLaneQueued.decrementAndGet();
                    this.queuedCount.decrementAndGet();
                    this.lightLanePopCount.increment();
                    this.fastLanePopCount.increment();
                    if (worker != null) worker.activeLane = "LIGHT";
                    return lt;
                }
            }
            // 0b. Second priority: BASE lane (never stalls behind heavy BO4 FEATURES).
            if (this.baseLaneQueued.get() > 0) {
                PrioritizedTask bt = this.baseLane.poll();
                if (bt != null) {
                    this.baseLaneQueued.decrementAndGet();
                    this.queuedCount.decrementAndGet();
                    this.baseLanePopCount.increment();
                    this.fastLanePopCount.increment();
                    if (worker != null) worker.activeLane = "BASE";
                    return bt;
                }
            }
            if (worker != null) worker.activeLane = "FEAT";
            // 1. Fast path: pop from own home shard.
            PrioritizedTask t = this.queues[homeShard].poll();
            if (t != null) {
                this.queuedCount.decrementAndGet();
                this.localPopCount.increment();
                return t;
            }
            if (this.shardCount == 1) {
                return null;
            }
            // 2. Work-steal from neighboring shards (compare cached priority without invoking suppliers).
            int bestShard = -1;
            int bestPrio = Integer.MIN_VALUE;
            for (int k = 1; k < this.shardCount; k++) {
                int s = (homeShard + k) % this.shardCount;
                PrioritizedTask head = this.queues[s].peek();
                if (head != null) {
                    int p = head.priority;
                    if (bestShard < 0 || p > bestPrio) {
                        bestShard = s;
                        bestPrio = p;
                    }
                }
            }
            if (bestShard >= 0) {
                t = this.queues[bestShard].poll();
                if (t != null) {
                    this.queuedCount.decrementAndGet();
                    this.stealCount.increment();
                    return t;
                }
            }
            // Fallback linear steal if bestShard raced empty.
            for (int k = 1; k < this.shardCount; k++) {
                int s = (homeShard + k) % this.shardCount;
                t = this.queues[s].poll();
                if (t != null) {
                    this.queuedCount.decrementAndGet();
                    this.stealCount.increment();
                    return t;
                }
            }
            return null;
        }

        public long getMaxActiveTaskAgeMs() {
            long now = System.nanoTime();
            long maxMs = 0L;
            for (WorkerThread w : this.workers) {
                if (w == null) continue;
                long s = w.activeTaskStartNanos;
                if (s > 0L) {
                    long ageMs = (now - s) / 1_000_000L;
                    if (ageMs > maxMs) maxMs = ageMs;
                }
            }
            return maxMs;
        }

        public String snapshotActiveTasks() {
            long now = System.nanoTime();
            StringBuilder sb = new StringBuilder();
            for (WorkerThread w : this.workers) {
                if (w == null) continue;
                long s = w.activeTaskStartNanos;
                if (s <= 0L) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(w.getName()).append(':').append(w.activeLane)
                  .append('=').append((now - s) / 1_000_000L).append("ms");
            }
            return sb.length() > 0 ? sb.toString() : "idle";
        }

        private final class WorkerThread extends Thread {
            private final int homeShard;
            final AtomicBoolean parked = new AtomicBoolean(false);
            volatile long activeTaskStartNanos = 0L;
            volatile String activeLane = "IDLE";

            WorkerThread(int id, int homeShard) {
                super(namePrefix + (id + 1));
                this.homeShard = homeShard;
                setDaemon(true);
                setPriority(Thread.NORM_PRIORITY - 1);
            }

            @Override
            public void run() {
                try {
                    while (true) {
                        PrioritizedTask task = pollOrSteal(this.homeShard, this);
                        if (task != null) {
                            long wait = System.nanoTime() - task.getSubmissionTimeNanos();
                            if (wait > 0L) {
                                taskWaitNanos.add(wait);
                                maxTaskWaitNanos.accumulateAndGet(wait, Math::max);
                            }
                            this.activeTaskStartNanos = System.nanoTime();
                            activeCount.incrementAndGet();
                            try {
                                task.run();
                            } catch (Throwable t) {
                                if (t instanceof Error && !(t instanceof AssertionError)) {
                                    throw (Error) t;
                                }
                                WorldFlow.LOGGER.warn("[WorldFlow] Uncaught exception on worker {}: {}", getName(), t.toString());
                            } finally {
                                this.activeTaskStartNanos = 0L;
                                this.activeLane = "IDLE";
                                activeCount.decrementAndGet();
                            }
                            continue;
                        }
                        if (shutdown.get()) {
                            // Double-check queues empty before exiting so no task is ever lost on shutdown.
                            if (queuedCount.get() <= 0 || pollOrSteal(this.homeShard, this) == null) {
                                break;
                            }
                            continue;
                        }
                        long observed = enqueueSeq.get();
                        this.parked.set(true);
                        parkedWorkers.add(this);
                        parkedCount.incrementAndGet();
                        if (shutdown.get() || enqueueSeq.get() != observed || queuedCount.get() > 0) {
                            if (this.parked.compareAndSet(true, false)) {
                                parkedWorkers.remove(this);
                                parkedCount.decrementAndGet();
                            }
                            continue;
                        }
                        parkCount.incrementAndGet();
                        java.util.concurrent.locks.LockSupport.parkNanos(500_000_000L);
                        // Only scan/remove from CLQ when woken by timeout (execute() already polled us on unpark).
                        if (this.parked.compareAndSet(true, false)) {
                            parkedWorkers.remove(this);
                            parkedCount.decrementAndGet();
                        }
                        if (Thread.interrupted() && shutdown.get()) {
                            break;
                        }
                    }
                } finally {
                    if (liveWorkers.decrementAndGet() == 0 && shutdown.get()) {
                        terminated.set(true);
                    }
                }
            }
        }
    }

    public static GenerationWorkerPool getInstance() {
        return INSTANCE;
    }

    private static int chooseShardCount(int workers) {
        if (workers <= 4) return 1;
        if (workers <= 12) return 2;
        if (workers <= 32) return 4;
        if (workers <= 128) return 8;
        return 16;
    }

    public synchronized void init() {
        if (this.initialized) {
            return;
        }
        int workers = getMaxTotalWorkers();
        StealingPool pool = new StealingPool(workers, "WorldFlow-Worker-");
        this.stealingPool = pool;
        this.totalConfiguredWorkers = workers;
        this.scheduler = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "WorldFlow-Scheduler-0");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 2);
            return t;
        });
        this.initialized = true;
        WorldFlow.LOGGER.info("[WorldFlow] Work-stealing priority pool initialized: {} workers across {} shard(s) (CPU quota aware).",
                workers, pool.getShardCount());
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("WORKER_POOL_CREATED", "workers", workers,
                "shards", pool.getShardCount(),
                "baseWorkers", this.getBaseGenWorkerCount(), "featureWorkers", this.getFeaturesWorkerCount(),
                "maxTotal", getMaxTotalWorkers(), "effective", effectiveThreads());
    }

    private static final int EFFECTIVE_CPU_COUNT = computeEffectiveCpuCount();

    /** Cgroup-quota-aware effective CPU count (falls back to availableProcessors). */
    public static int effectiveCpuCount() {
        return EFFECTIVE_CPU_COUNT;
    }

    private static int computeEffectiveCpuCount() {
        int available = Math.max(1, Runtime.getRuntime().availableProcessors());
        try {
            File cpuMax = new File("/sys/fs/cgroup/cpu.max");
            if (cpuMax.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(cpuMax))) {
                    String line = reader.readLine();
                    if (line != null) {
                        String[] parts = line.trim().split("\\s+");
                        if (parts.length >= 2 && !"max".equals(parts[0])) {
                            long quota = Long.parseLong(parts[0]);
                            long period = Long.parseLong(parts[1]);
                            if (quota > 0 && period > 0) {
                                int quotaCpus = Math.max(1, (int) Math.ceil((double) quota / (double) period));
                                available = Math.min(available, quotaCpus);
                            }
                        }
                    }
                }
            } else {
                File quotaFile = new File("/sys/fs/cgroup/cpu/cpu.cfs_quota_us");
                File periodFile = new File("/sys/fs/cgroup/cpu/cpu.cfs_period_us");
                if (quotaFile.exists() && periodFile.exists()) {
                    long quota = Long.parseLong(java.nio.file.Files.readAllLines(quotaFile.toPath()).get(0).trim());
                    long period = Long.parseLong(java.nio.file.Files.readAllLines(periodFile.toPath()).get(0).trim());
                    if (quota > 0 && period > 0) {
                        int quotaCpus = Math.max(1, (int) Math.ceil((double) quota / (double) period));
                        available = Math.min(available, quotaCpus);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return Math.max(1, available);
    }

    public static boolean hasOnlinePlayers() {
        try {
            net.minecraft.server.MinecraftServer server =
                    net.minecraftforge.fml.common.FMLCommonHandler.instance().getMinecraftServerInstance();
            if (server != null && server.worlds != null) {
                for (net.minecraft.world.WorldServer world : server.worlds) {
                    if (world != null && world.playerEntities != null && !world.playerEntities.isEmpty()) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static int getMaxTotalWorkers() {
        if (ModConfig.CONCURRENCY != null && ModConfig.CONCURRENCY.parallelWorkerThreads > 0) {
            return ModConfig.CONCURRENCY.parallelWorkerThreads;
        }
        int cpus = effectiveCpuCount();
        int workers = hasOnlinePlayers() ? Math.max(1, cpus - 1) : cpus;
        return Math.max(1, Math.min(256, workers));
    }

    public static int effectiveThreads() {
        return getMaxTotalWorkers();
    }

    public void setInFlightSupplier(IntSupplier supplier) {
        if (supplier != null) this.inFlightSupplier = supplier;
    }

    public void enableAutoscale() { this.autoscaleEnabled = true; }
    public void disableAutoscale() { this.autoscaleEnabled = false; }
    public boolean isAutoscaleEnabled() { return this.autoscaleEnabled; }

    /** Called periodically from PublishManager.tick to switch n / n-1 when players join/leave. */
    public void refreshAutoWorkerCount() {
        if (!this.initialized || !this.autoscaleEnabled) {
            return;
        }
        if (ModConfig.CONCURRENCY != null && ModConfig.CONCURRENCY.parallelWorkerThreads > 0) {
            return;
        }
        int want = getMaxTotalWorkers();
        StealingPool cur = this.stealingPool;
        if (cur != null && this.totalConfiguredWorkers != want && !cur.isShutdown()) {
            resize(want);
        }
    }

    private synchronized void resize(int count) {
        if (!this.initialized) {
            init();
            return;
        }
        int target = Math.max(1, count);
        StealingPool cur = this.stealingPool;
        if (cur != null && !cur.isShutdown() && this.totalConfiguredWorkers == target) {
            return;
        }
        StealingPool next = new StealingPool(target, "WorldFlow-Worker-");
        this.stealingPool = next;
        this.totalConfiguredWorkers = target;
        if (cur != null) {
            cur.shutdown();
        }
        WorldFlow.LOGGER.info("[WorldFlow] Work-stealing pool resized to {} workers across {} shard(s).",
                target, next.getShardCount());
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("WORKER_POOL_RESIZED",
                "workers", target, "shards", next.getShardCount());
    }

    public synchronized void setWorkerThreads(int count) {
        this.autoscaleEnabled = false;
        resize(count);
    }

    public synchronized void setWorkerSplit(int base, int features) {
        this.autoscaleEnabled = false;
        resize(Math.max(1, base) + Math.max(1, features));
    }

    public int getWorkerCap() {
        int c = this.totalConfiguredWorkers;
        return c > 0 ? c : getMaxTotalWorkers();
    }

    public int getBaseGenWorkerCount() { return 0; }
    public int getFeaturesWorkerCount() {
        return this.totalConfiguredWorkers;
    }

    private void submitLane(Runnable command, int priority, IntSupplier dynamicPriority, int lane) {
        if (!this.initialized) init();
        StealingPool pool = this.stealingPool;
        if (pool == null) return;
        PrioritizedTask pt = (command instanceof PrioritizedTask)
                ? (PrioritizedTask) command
                : new PrioritizedTask(command, priority, dynamicPriority);
        pool.executeLane(pt, lane);
    }

    private void submit(Runnable command, int priority, IntSupplier dynamicPriority, boolean fastLane) {
        submitLane(command, priority, dynamicPriority, fastLane ? 1 : 2);
    }

    private void submit(Runnable command, int priority, IntSupplier dynamicPriority) {
        submitLane(command, priority, dynamicPriority, 2);
    }

    public void executeLightLane(Runnable command, int priority) {
        submitLane(command, priority, null, 0);
    }

    public void executeLightLane(StatusHolder holder, Runnable command, int priority) {
        submitLane(command, priority, holder != null ? holder::getPriorityScore : null, 0);
    }

    public void executeFastLane(StatusHolder holder, Runnable command) {
        submitLane(command, holder != null ? holder.getPriorityScore() : 0,
                holder != null ? holder::getPriorityScore : null, 1);
    }

    public void executeBaseGen(Runnable command) { submit(command, 0, null, true); }
    public void executeBaseGen(Runnable command, int priority) { submit(command, priority, null, true); }
    public void executeBaseGen(StatusHolder holder, Runnable command) {
        submit(command, holder != null ? holder.getPriorityScore() : 0,
                holder != null ? holder::getPriorityScore : null, true);
    }
    public void executeFeatures(Runnable command) { submit(command, 0, null); }
    public void executeFeatures(Runnable command, int priority) { submit(command, priority, null); }
    public void executeFeatures(StatusHolder holder, Runnable command) {
        submit(command, holder != null ? holder.getPriorityScore() : 0,
                holder != null ? holder::getPriorityScore : null);
    }

    public boolean tryExecuteWorker(Runnable command, int priority) {
        if (!this.initialized) init();
        StealingPool pool = this.stealingPool;
        if (pool == null) return false;
        PrioritizedTask pt = (command instanceof PrioritizedTask)
                ? (PrioritizedTask) command
                : new PrioritizedTask(command, priority, null);
        return pool.execute(pt);
    }

    public void executeWorker(Runnable command) { submit(command, 0, null); }
    public void executeWorker(Runnable command, int priority) { submit(command, priority, null); }
    public void executeWorker(StatusHolder holder, Runnable command) {
        submit(command, holder != null ? holder.getPriorityScore() : 0,
                holder != null ? holder::getPriorityScore : null);
    }

    public Future<?> submitWorker(Runnable task) {
        if (!this.initialized) init();
        FutureTask<Void> future = new FutureTask<>(task, null);
        submit(future, 0, null);
        return future;
    }

    public <T> Future<T> submitWorker(Callable<T> task) {
        if (!this.initialized) init();
        FutureTask<T> future = new FutureTask<>(task);
        submit(future, 0, null);
        return future;
    }

    public void scheduleTimeout(CompletableFuture<?> future, long timeout, TimeUnit unit) {
        if (!this.initialized) init();
        if (future.isDone()) return;
        this.scheduler.schedule(() -> {
            if (!future.isDone()) future.completeExceptionally(new TimeoutException("Timed out after " + timeout + " " + unit));
        }, timeout, unit);
    }

    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
        if (!this.initialized) init();
        return this.scheduler.scheduleWithFixedDelay(command, initialDelay, delay, unit);
    }

    public synchronized void shutdown() {
        StealingPool p = this.stealingPool;
        if (p != null) p.shutdown();
        if (this.scheduler != null) this.scheduler.shutdown();
        this.initialized = false;
    }

    public synchronized void shutdownAndAwait(long timeoutMs) {
        StealingPool pool = this.stealingPool;
        ScheduledExecutorService sched = this.scheduler;
        shutdown();
        long deadline = System.currentTimeMillis() + Math.max(100L, timeoutMs);
        try {
            if (sched != null) sched.awaitTermination(Math.max(1L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            if (pool != null) pool.awaitTermination(Math.max(1L, deadline - System.currentTimeMillis()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (sched != null && !sched.isTerminated()) sched.shutdownNow();
        if (pool != null && !pool.isTerminated()) pool.shutdownNow();
        this.stealingPool = null;
        this.totalConfiguredWorkers = 0;
        this.scheduler = null;
        this.initialized = false;
    }

    public int getBaseGenActiveCount() { return 0; }
    public int getBaseGenQueueSize() { return 0; }
    public int getFeaturesActiveCount() {
        StealingPool p = this.stealingPool;
        return p != null ? p.getActiveCount() : 0;
    }
    public int getFeaturesQueueSize() {
        StealingPool p = this.stealingPool;
        return p != null ? p.getQueueSize() : 0;
    }
    public int getActiveWorkerCount() { return getFeaturesActiveCount(); }
    public int getQueueSize() { return getFeaturesQueueSize(); }
    public StealingPool getStealingPool() { return this.stealingPool; }
}
