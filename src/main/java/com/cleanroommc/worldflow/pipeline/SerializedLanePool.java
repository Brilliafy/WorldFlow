package com.cleanroommc.worldflow.pipeline;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-mod single-writer actor lanes sharing the worker pool. In strict mode tasks are
 * queued by canonical chunk (cx, cz) order so stateful mod generators see the same
 * chunk order as single-threaded generation; arrival mode preserves submission order.
 */
public final class SerializedLanePool {

    public static final SerializedLanePool INSTANCE = new SerializedLanePool();

    private static final AtomicLong SEQ = new AtomicLong();

    private static final class LaneTask implements Comparable<LaneTask> {
        final int cx;
        final int cz;
        final long orderKey;
        final long seq;
        final Runnable task;
        final boolean strict;
        final boolean requestOrdered;

        LaneTask(int cx, int cz, long orderKey, long seq, Runnable task, boolean strict, boolean requestOrdered) {
            this.cx = cx;
            this.cz = cz;
            this.orderKey = orderKey;
            this.seq = seq;
            this.task = task;
            this.strict = strict;
            this.requestOrdered = requestOrdered;
        }

        @Override
        public int compareTo(LaneTask o) {
            if (this.requestOrdered && o.requestOrdered) {
                int k = Long.compare(this.orderKey, o.orderKey);
                if (k != 0) return k;
                return Long.compare(this.seq, o.seq);
            }
            if (this.strict) {
                int c = Integer.compare(this.cx, o.cx);
                if (c != 0) return c;
                c = Integer.compare(this.cz, o.cz);
                if (c != 0) return c;
            }
            return Long.compare(this.seq, o.seq);
        }
    }

    private static final class Lane {
        final PriorityBlockingQueue<LaneTask> queue = new PriorityBlockingQueue<>();
        final AtomicBoolean running = new AtomicBoolean(false);
        final int priority;

        Lane(int priority) {
            this.priority = priority;
        }
    }

    private final ConcurrentHashMap<String, Lane> lanes = new ConcurrentHashMap<>();

    private SerializedLanePool() {
    }

    public static SerializedLanePool getInstance() {
        return INSTANCE;
    }

    public void execute(String laneKey, Runnable task) {
        execute(laneKey, 0, 0, task);
    }

    public void execute(String laneKey, int cx, int cz, Runnable task) {
        if (task == null) {
            return;
        }
        String key = laneKey != null ? laneKey : "default";
        boolean planner = key.startsWith("otg-bo4-planner");
        boolean strict = planner;
        Lane lane = this.lanes.computeIfAbsent(key, k -> new Lane(planner ? 50000 : 0));
        lane.queue.add(new LaneTask(cx, cz, 0L, SEQ.getAndIncrement(), task, strict, false));
        schedule(lane);
    }

    /** Request-ordered global lane: tasks execute in ascending request order key. */
    public void executeOrdered(String laneKey, long orderKey, Runnable task) {
        if (task == null) {
            return;
        }
        String key = laneKey != null ? laneKey : "default";
        Lane lane = this.lanes.computeIfAbsent(key, k -> new Lane(0));
        lane.queue.add(new LaneTask(0, 0, orderKey, SEQ.getAndIncrement(), task, true, true));
        schedule(lane);
    }

    private void schedule(Lane lane) {
        if (lane.running.compareAndSet(false, true)) {
            if (!GenerationWorkerPool.getInstance().tryExecuteWorker(() -> drain(lane), lane.priority)) {
                lane.running.set(false);
            }
        }
    }

    private void drain(Lane lane) {
        try {
            int budget = 32;
            LaneTask task;
            while (budget-- > 0 && (task = lane.queue.poll()) != null) {
                try {
                    task.task.run();
                } catch (Throwable t) {
                    WorldFlow.LOGGER.error("[WorldFlow] Serialized lane task failed", t);
                }
            }
        } finally {
            lane.running.set(false);
            if (!lane.queue.isEmpty()) {
                schedule(lane);
            }
        }
    }

    public void clear() {
        for (Lane lane : this.lanes.values()) {
            lane.queue.clear();
            lane.running.set(false);
        }
    }
}
