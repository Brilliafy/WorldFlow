package com.cleanroommc.worldflow.pipeline;

import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.world.chunk.Chunk;

/**
 * Mixin interface accessor for PlayerChunkMapEntry to allow setting the underlying Chunk
 * and dispatching worker-pre-encoded {@link SPacketChunkData} packets on publish.
 */
public interface IPlayerChunkMapEntry {

    void worldflow$setChunk(Chunk chunk);

    boolean worldflow$sendPreEncoded(SPacketChunkData packet);

    /** Sends a section-only {@link SPacketChunkData} update for modified light sections. */
    boolean worldflow$sendLightUpdate(int dirtySectionMask);

}
