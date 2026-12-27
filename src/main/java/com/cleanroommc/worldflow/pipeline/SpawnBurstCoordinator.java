package com.cleanroommc.worldflow.pipeline;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Coordinates an initial radial spawn-burst phase when a player spawns into a new world
 * (or enters a dimension whose spawn chunk is not yet generated).
 *
 * <p>Guarantees the player's own chunk (ring 0) and expanding Chebyshev rings (ring 1..R)
 * strictly preempt every non-burst request across admission, {@code baseLane}, {@code lightLane},
 * {@code FEATURES}, deferred region locks, and {@code PublishManager} packet dispatch — while
 * keeping all worker threads fully parallel across disjoint chunks. Once all rings complete
 * (or the 15s safety timeout expires), the dimension cleanly reverts to normal {@code PLAYER}
 * distance + forward-cone scheduling.</p>
 */
public final class SpawnBurstCoordinator {

    public static final SpawnBurstCoordinator INSTANCE = new SpawnBurstCoordinator();

    /** Strictly above normal PLAYER (20_000) and IMMEDIATE (30_000). */
    public static final int SPAWN_BURST_BASE_PRIORITY = 40_000;
    private static final int RING_PRIORITY_STEP = 500;
    private static final long BURST_TIMEOUT_NANOS = 15_000_000_000L;

    private static final long BURST_PUBLISH_BUDGET_NANOS = 6_000_000L;
    private static final long BURST_MAX_PACKETS_PER_TICK = 24L;

    private final ConcurrentHashMap<Integer, BurstState> states = new ConcurrentHashMap<>();

    private static final class BurstState {
        final int dim;
        final int centerX;
        final int centerZ;
        final int radius;
        final long startedAtNanos;
        final AtomicInteger[] remainingByRing;
        final AtomicInteger totalRemaining;
        final AtomicBoolean active = new AtomicBoolean(true);
        final AtomicBoolean preQueued = new AtomicBoolean(false);
        final AtomicLong ring0DoneNanos = new AtomicLong(0L);
        final AtomicLong ring2DoneNanos = new AtomicLong(0L);
        final java.util.Set<Long> countedChunks = ConcurrentHashMap.newKeySet();

        BurstState(int dim, int centerX, int centerZ, int radius) {
            this.dim = dim;
            this.centerX = centerX;
            this.centerZ = centerZ;
            this.radius = radius;
            this.startedAtNanos = System.nanoTime();
            this.remainingByRing = new AtomicInteger[radius + 1];
            int total = 0;
            for (int r = 0; r <= radius; r++) {
                int count = (r == 0) ? 1 : (r * 8);
                this.remainingByRing[r] = new AtomicInteger(count);
                total += count;
            }
            this.totalRemaining = new AtomicInteger(total);
        }

        int ringOf(int cx, int cz) {
            return Math.max(Math.abs(cx - this.centerX), Math.abs(cz - this.centerZ));
        }

        boolean hasInnerRingPending(int maxRing) {
            int limit = Math.min(maxRing, this.radius);
            for (int r = 0; r <= limit; r++) {
                if (this.remainingByRing[r].get() > 0) {
                    return true;
                }
            }
            return false;
        }
    }

    private SpawnBurstCoordinator() {
    }

    public void reset() {
        this.states.clear();
    }

    public boolean isBurstActive(int dim) {
        BurstState s = this.states.get(dim);
        return s != null && s.active.get();
    }

    public boolean isInnerBurstActive(int dim) {
        BurstState s = this.states.get(dim);
        return s != null && s.active.get() && s.hasInnerRingPending(2);
    }

    public long getPublishBudgetNanos(int dim, long defaultNanos) {
        return isInnerBurstActive(dim) ? BURST_PUBLISH_BUDGET_NANOS : defaultNanos;
    }

    public long getMaxPacketsPerTick(int dim, long defaultMax) {
        return isInnerBurstActive(dim) ? BURST_MAX_PACKETS_PER_TICK : defaultMax;
    }

    /** Returns burst center chunk coordinates as packed long, or null when no burst is active. */
    public int[] getActiveCenter(int dim) {
        BurstState s = this.states.get(dim);
        if (s == null || !s.active.get()) {
            return null;
        }
        return new int[]{s.centerX, s.centerZ, s.radius};
    }

    /**
     * Activates the initial radial burst once per dimension if the player's current chunk is
     * neither loaded nor already saved on disk. Safe to call repeatedly from providePlayerChunk.
     */
    public void ensureStarted(WorldServer world, int playerChunkX, int playerChunkZ) {
        if (world == null || ModConfig.CONCURRENCY == null
                || !ModConfig.CONCURRENCY.enableInitialRadialSpawn
                || !ModConfig.CONCURRENCY.enableParallelGeneration) {
            return;
        }
        int dim = DimChunkKey.dimOf(world);
        if (this.states.containsKey(dim)) {
            return;
        }
        // Only activate for fresh/ungenerated spawn areas (existing saved worlds skip straight to normal mode).
        Chunk loaded = world.getChunkProvider().getLoadedChunk(playerChunkX, playerChunkZ);
        if (loaded != null && loaded.isTerrainPopulated() && loaded.isLightPopulated()) {
            BurstState skipped = new BurstState(dim, playerChunkX, playerChunkZ, 0);
            skipped.active.set(false);
            this.states.putIfAbsent(dim, skipped);
            return;
        }
        if (world.getChunkProvider().chunkLoader != null
                && world.getChunkProvider().chunkLoader.isChunkGeneratedAt(playerChunkX, playerChunkZ)) {
            BurstState skipped = new BurstState(dim, playerChunkX, playerChunkZ, 0);
            skipped.active.set(false);
            this.states.putIfAbsent(dim, skipped);
            return;
        }

        int viewDist = 6;
        try {
            if (world.getMinecraftServer() != null && world.getMinecraftServer().getPlayerList() != null) {
                viewDist = Math.max(2, world.getMinecraftServer().getPlayerList().getViewDistance());
            }
        } catch (Throwable ignored) {
        }
        int cfgRadius = Math.max(2, Math.min(16, ModConfig.CONCURRENCY.initialRadialSpawnRadius));
        int radius = Math.min(viewDist, cfgRadius);

        BurstState created = new BurstState(dim, playerChunkX, playerChunkZ, radius);
        BurstState prev = this.states.putIfAbsent(dim, created);
        if (prev != null) {
            return;
        }
        WorldFlow.LOGGER.info(
                "[WorldFlow] Starting initial radial spawn burst for dim {} at chunk [{}, {}] (radius={}, chunks={}).",
                dim, playerChunkX, playerChunkZ, radius, created.totalRemaining.get());

        if (created.preQueued.compareAndSet(false, true)) {
            enqueueRings(world, created);
        }
    }

    /**
     * Submits ring 0, then ring 1, ..., ring R ordered by Euclidean distance within each ring.
     * Workers still execute disjoint chunks concurrently across all cores; selection order is
     * strictly radial outward from the player's chunk.
     */
    private void enqueueRings(WorldServer world, BurstState state) {
        GenerationScheduler scheduler = GenerationScheduler.getInstance();
        int rMax = state.radius;
        for (int r = 0; r <= rMax; r++) {
            List<int[]> ring = new ArrayList<>(r == 0 ? 1 : r * 8);
            if (r == 0) {
                ring.add(new int[]{0, 0, 0});
            } else {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                            continue;
                        }
                        ring.add(new int[]{dx, dz, dx * dx + dz * dz});
                    }
                }
                ring.sort((a, b) -> Integer.compare(a[2], b[2]));
            }
            for (int i = 0; i < ring.size(); i++) {
                int[] off = ring.get(i);
                int cx = state.centerX + off[0];
                int cz = state.centerZ + off[1];
                scheduler.requestChunk(world, cx, cz, ChunkStatus.FULL, GenerationPriority.PLAYER);
            }
        }
    }

    /**
     * Computes radial burst priority if a burst is active and {@code (cx, cz)} falls inside it.
     * Returns {@code Integer.MIN_VALUE} when no burst applies (caller uses normal scoring).
     */
    public int priorityScoreFor(int dim, int cx, int cz) {
        BurstState s = this.states.get(dim);
        if (s == null || !s.active.get()) {
            return Integer.MIN_VALUE;
        }
        int dx = cx - s.centerX;
        int dz = cz - s.centerZ;
        int ring = Math.max(Math.abs(dx), Math.abs(dz));
        if (ring > s.radius) {
            return Integer.MIN_VALUE;
        }
        int distSq = dx * dx + dz * dz;
        // distSq * 1 guarantees strict Chebyshev-ring monotonicity even at max radius=16
        // (max ring-15 corner delta vs ring-16 edge is 450 - 256 = 194 < 500) and stays > 30_000.
        return SPAWN_BURST_BASE_PRIORITY - ring * RING_PRIORITY_STEP - distSq;
    }

    /** Returns Chebyshev ring distance if active and inside burst radius, else {@code Integer.MAX_VALUE}. */
    public int ringOf(int dim, int cx, int cz) {
        BurstState s = this.states.get(dim);
        if (s == null || !s.active.get()) {
            return Integer.MAX_VALUE;
        }
        int ring = s.ringOf(cx, cz);
        return ring <= s.radius ? ring : Integer.MAX_VALUE;
    }

    public void checkTimeout(int dim) {
        BurstState s = this.states.get(dim);
        if (s == null || !s.active.get()) {
            return;
        }
        long elapsed = System.nanoTime() - s.startedAtNanos;
        if (elapsed >= BURST_TIMEOUT_NANOS) {
            finishBurst(s, true);
        }
    }

    public void onChunkPublished(int dim, int cx, int cz) {
        BurstState s = this.states.get(dim);
        if (s == null || !s.active.get()) {
            return;
        }
        int ring = s.ringOf(cx, cz);
        if (ring > s.radius) {
            return;
        }
        long key = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
        if (!s.countedChunks.add(key)) {
            return;
        }
        long now = System.nanoTime();
        if (s.remainingByRing[ring].decrementAndGet() <= 0) {
            if (ring == 0) {
                s.ring0DoneNanos.compareAndSet(0L, now);
            }
            if (!s.hasInnerRingPending(2)) {
                s.ring2DoneNanos.compareAndSet(0L, now);
            }
        }
        if (s.totalRemaining.decrementAndGet() <= 0) {
            finishBurst(s, false);
        } else if (now - s.startedAtNanos >= BURST_TIMEOUT_NANOS) {
            finishBurst(s, true);
        }
    }

    private void finishBurst(BurstState s, boolean timedOut) {
        if (!s.active.compareAndSet(true, false)) {
            return;
        }
        long now = System.nanoTime();
        long ring0Ms = s.ring0DoneNanos.get() > 0L ? (s.ring0DoneNanos.get() - s.startedAtNanos) / 1_000_000L : -1L;
        long ring2Ms = s.ring2DoneNanos.get() > 0L ? (s.ring2DoneNanos.get() - s.startedAtNanos) / 1_000_000L : -1L;
        long totalMs = (now - s.startedAtNanos) / 1_000_000L;
        WorldFlow.LOGGER.info(
                "[WorldFlow] Radial spawn burst {} for dim {} center=[{}, {}] r={} ring0={}ms ring2={}ms total={}ms remaining={}.",
                timedOut ? "timed out" : "complete",
                s.dim, s.centerX, s.centerZ, s.radius, ring0Ms, ring2Ms, totalMs, s.totalRemaining.get());
        GenerationScheduler.getInstance().forceRefreshPendingPriorities(s.dim);
    }

    /** Convenience helper for callers that already hold a player list. */
    public static void tryStartForNearestPlayer(WorldServer world, int fallbackChunkX, int fallbackChunkZ) {
        if (world == null || ModConfig.CONCURRENCY == null
                || !ModConfig.CONCURRENCY.enableInitialRadialSpawn) {
            return;
        }
        int dim = DimChunkKey.dimOf(world);
        if (INSTANCE.states.containsKey(dim)) {
            return;
        }
        List<EntityPlayer> players = world.playerEntities;
        if (players != null && !players.isEmpty()) {
            EntityPlayer p = players.get(0);
            if (p != null) {
                int px = ((int) Math.floor(p.posX)) >> 4;
                int pz = ((int) Math.floor(p.posZ)) >> 4;
                INSTANCE.ensureStarted(world, px, pz);
                return;
            }
        }
        INSTANCE.ensureStarted(world, fallbackChunkX, fallbackChunkZ);
    }

    /** Exposed for unit/model verification of ring count math. */
    public static int expectedChunkCountForRadius(int radius) {
        int side = (Math.max(0, radius) << 1) + 1;
        return side * side;
    }

    /** Exposed for debugging active ring counts. */
    public String describeState(int dim) {
        BurstState s = this.states.get(dim);
        if (s == null) return "none";
        int[] rem = new int[s.remainingByRing.length];
        for (int i = 0; i < rem.length; i++) rem[i] = s.remainingByRing[i].get();
        return "dim=" + dim + " active=" + s.active.get() + " center=[" + s.centerX + "," + s.centerZ
                + "] rem=" + Arrays.toString(rem);
    }
}
