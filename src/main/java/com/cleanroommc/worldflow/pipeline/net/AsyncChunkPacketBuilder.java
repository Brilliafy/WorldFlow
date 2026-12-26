package com.cleanroommc.worldflow.pipeline.net;

import com.cleanroommc.worldflow.pipeline.StatusHolder;
import com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Off-thread builder for vanilla-wire-compatible {@link SPacketChunkData} packets.
 *
 * <p>Runs on a WorldFlow worker right after {@code LIGHT} finishes so the main server tick
 * thread only has to dispatch an immutable pre-encoded packet object instead of compressing
 * block arrays and serializing tile-entity NBT synchronously during publish.</p>
 */
public final class AsyncChunkPacketBuilder {

    private static final int FULL_CHUNK_SECTION_MASK = 65535;

    public static final AtomicLong BUILT_COUNT = new AtomicLong();
    public static final AtomicLong FAILED_COUNT = new AtomicLong();
    public static final AtomicLong TOTAL_BUILD_NANOS = new AtomicLong();
    public static final AtomicLong MAX_BUILD_NANOS = new AtomicLong();
    public static final AtomicLong SENT_COUNT = new AtomicLong();
    public static final AtomicLong FALLBACK_NULL_COUNT = new AtomicLong();
    public static final AtomicLong FALLBACK_LATE_STAGED_COUNT = new AtomicLong();

    private AsyncChunkPacketBuilder() {
    }

    /**
     * Pre-encodes a full-chunk {@link SPacketChunkData} if a player is waiting for it.
     * Safe to invoke from worker threads after {@code LIGHT} has populated skylight/blocklight
     * and before the chunk is published to {@code loadedChunks}.
     */
    public static void buildIfRequested(StatusHolder holder, WorldServer world, Chunk chunk) {
        if (holder == null || world == null || chunk == null || chunk.getWorld() != world) {
            return;
        }
        if (!holder.isPlayerRequested()) {
            return;
        }
        long start = System.nanoTime();
        java.util.concurrent.locks.ReentrantLock chunkLock = chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                ? ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$chunkLock() : null;
        if (chunkLock != null) {
            chunkLock.lock();
        }
        // Skip Alfheim's SPacketChunkDataMixin main-world light flush during worker encoding.
        AlfheimThreadLocalLight.setSkipPacketLightFlush(true);
        try {
            if (chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) {
                ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$setPacketDirty(false);
            }
            SPacketChunkData packet = new SPacketChunkData(chunk, FULL_CHUNK_SECTION_MASK);
            int mask = packet.getExtractedSize();
            if (mask == 0 || chunk.getTopFilledSegment() <= 0) {
                int dim = world.provider != null ? world.provider.getDimension() : 0;
                // The End (dim=1) and Aether (dim=4) legitimately have all-air void chunks.
                if (dim != 1 && dim != 4) {
                    com.cleanroommc.worldflow.WorldFlow.LOGGER.warn(
                            "[WF-EMPTY-PKT] dim={} chunk=[{}, {}] mask=0x{} topSeg={} terrainPop={} lightPop={}",
                            dim, chunk.x, chunk.z, Integer.toHexString(mask), chunk.getTopFilledSegment(),
                            chunk.isTerrainPopulated(), chunk.isLightPopulated());
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.log("EMPTY_PKT",
                            "dim", dim, "x", chunk.x, "z", chunk.z, "mask", mask, "topSeg", chunk.getTopFilledSegment());
                }
            }
            holder.setPreEncodedPacket(packet);
            long dur = System.nanoTime() - start;
            BUILT_COUNT.incrementAndGet();
            TOTAL_BUILD_NANOS.addAndGet(dur);
            MAX_BUILD_NANOS.accumulateAndGet(dur, Math::max);
        } catch (Throwable t) {
            FAILED_COUNT.incrementAndGet();
            com.cleanroommc.worldflow.debug.SilentErrorTracker.record("AsyncChunkPacketBuilder.build", t);
            // Leave null so PublishManager falls back cleanly to vanilla entry.sendToPlayers().
            holder.setPreEncodedPacket(null);
        } finally {
            AlfheimThreadLocalLight.setSkipPacketLightFlush(false);
            if (chunkLock != null) {
                chunkLock.unlock();
            }
        }
    }
}
