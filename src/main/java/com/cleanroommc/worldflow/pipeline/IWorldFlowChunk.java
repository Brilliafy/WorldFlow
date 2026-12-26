package com.cleanroommc.worldflow.pipeline;

public interface IWorldFlowChunk {

    enum GenPath {
        UNKNOWN,
        INLINE,
        PIPELINE
    }

    GenPath worldflow$getGenPath();

    void worldflow$setGenPath(GenPath path);

    boolean worldflow$isPublished();

    void worldflow$setPublished(boolean published);

    /** One lock per logical chunk slot, shared by every ProtoChunk wrapper around it. */
    java.util.concurrent.locks.ReentrantLock worldflow$chunkLock();

    /** Transfers the stable lock when a ProtoChunk replaces its underlying Chunk. */
    void worldflow$setChunkLock(java.util.concurrent.locks.ReentrantLock lock);

    /** Recompute one column's heightmap after batched raw section writes. */
    void worldflow$updateHeightMapColumn(int localX, int localZ);

    /** Marks vanilla {@code Chunk.ticked} so {@code isPopulated()} is true for packet sending. */
    void worldflow$setTicked(boolean ticked);

    /** True when block data mutated after a worker pre-encoded SPacketChunkData. */
    boolean worldflow$isPacketDirty();

    void worldflow$setPacketDirty(boolean dirty);
}
