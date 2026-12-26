package com.cleanroommc.worldflow.pipeline;

import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;

/**
 * Immutable dimension-qualified chunk map key.
 * Prevents Overworld, Nether, End, and modded dimensions from colliding on (x, z)
 * in GenerationScheduler caches, in-flight maps, and pending queues.
 */
public final class DimChunkKey {
    public final int dim;
    public final long key;
    private final int hash;

    public DimChunkKey(int dim, long key) {
        this.dim = dim;
        this.key = key;
        long mixed = key ^ (key >>> 32);
        this.hash = 31 * dim + (int) mixed;
    }

    public static int dimOf(World world) {
        return (world != null && world.provider != null) ? world.provider.getDimension() : 0;
    }

    public static DimChunkKey of(int dim, int x, int z) {
        return new DimChunkKey(dim, ChunkPos.asLong(x, z));
    }

    public static DimChunkKey of(int dim, long chunkKey) {
        return new DimChunkKey(dim, chunkKey);
    }

    public static DimChunkKey of(World world, int x, int z) {
        return new DimChunkKey(dimOf(world), ChunkPos.asLong(x, z));
    }

    public static DimChunkKey of(World world, long chunkKey) {
        return new DimChunkKey(dimOf(world), chunkKey);
    }

    public int getX() {
        return (int) this.key;
    }

    public int getZ() {
        return (int) (this.key >> 32);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof DimChunkKey)) {
            return false;
        }
        DimChunkKey other = (DimChunkKey) o;
        return this.dim == other.dim && this.key == other.key;
    }

    @Override
    public int hashCode() {
        return this.hash;
    }

    @Override
    public String toString() {
        return "d" + this.dim + "[" + getX() + "," + getZ() + "]";
    }
}
