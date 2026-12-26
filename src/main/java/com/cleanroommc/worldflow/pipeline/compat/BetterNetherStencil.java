package com.cleanroommc.worldflow.pipeline.compat;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/**
 * RYOW-safe 2x2 chunk {@link ExtendedBlockStorage} read stencil for BetterNether chunk population
 * and smoothing. Standalone top-level class to avoid synthetic Mixin constructor params.
 */
public final class BetterNetherStencil {
    private final World world;
    private final BlockPos.MutableBlockPos tmpPos;
    private final ThreadLocalWorldView.GenerationWorkerContext ctx;
    private final int c0x;
    private final int c0z;
    private final long k00, k10, k01, k11;
    private final ExtendedBlockStorage[] e00, e10, e01, e11;
    private boolean s00, s10, s01, s11;

    public BetterNetherStencil(World world, BlockPos.MutableBlockPos tmpPos, int cx, int cz) {
        this.world = world;
        this.tmpPos = tmpPos;
        this.ctx = ThreadLocalWorldView.getContext();
        this.c0x = cx;
        this.c0z = cz;
        this.k00 = ChunkPos.asLong(cx, cz);
        this.k10 = ChunkPos.asLong(cx + 1, cz);
        this.k01 = ChunkPos.asLong(cx, cz + 1);
        this.k11 = ChunkPos.asLong(cx + 1, cz + 1);
        IChunkProvider cp = world.getChunkProvider();
        Chunk ch00 = cp.getLoadedChunk(cx, cz);
        Chunk ch10 = cp.getLoadedChunk(cx + 1, cz);
        Chunk ch01 = cp.getLoadedChunk(cx, cz + 1);
        Chunk ch11 = cp.getLoadedChunk(cx + 1, cz + 1);
        this.e00 = ch00 != null ? ch00.getBlockStorageArray() : null;
        this.e10 = ch10 != null ? ch10.getBlockStorageArray() : null;
        this.e01 = ch01 != null ? ch01.getBlockStorageArray() : null;
        this.e11 = ch11 != null ? ch11.getBlockStorageArray() : null;
        refreshStaged();
    }

    public void refreshStaged() {
        ThreadLocalWorldView.GenerationWorkerContext c = this.ctx;
        if (c != null) {
            this.s00 = c.hasStagedOverlayForChunk(this.k00);
            this.s10 = c.hasStagedOverlayForChunk(this.k10);
            this.s01 = c.hasStagedOverlayForChunk(this.k01);
            this.s11 = c.hasStagedOverlayForChunk(this.k11);
        }
    }

    public IBlockState get(int x, int y, int z) {
        if (y < 0 || y >= 256) {
            return Blocks.AIR.getDefaultState();
        }
        int dx = (x >> 4) - this.c0x;
        int dz = (z >> 4) - this.c0z;
        if ((dx | dz) == 0) {
            if (this.e00 != null && !this.s00) {
                ExtendedBlockStorage sec = this.e00[y >> 4];
                return (sec != null && sec != Chunk.NULL_BLOCK_STORAGE)
                        ? sec.get(x & 15, y & 15, z & 15) : Blocks.AIR.getDefaultState();
            }
        } else if (dx == 1 && dz == 0) {
            if (this.e10 != null && !this.s10) {
                ExtendedBlockStorage sec = this.e10[y >> 4];
                return (sec != null && sec != Chunk.NULL_BLOCK_STORAGE)
                        ? sec.get(x & 15, y & 15, z & 15) : Blocks.AIR.getDefaultState();
            }
        } else if (dx == 0 && dz == 1) {
            if (this.e01 != null && !this.s01) {
                ExtendedBlockStorage sec = this.e01[y >> 4];
                return (sec != null && sec != Chunk.NULL_BLOCK_STORAGE)
                        ? sec.get(x & 15, y & 15, z & 15) : Blocks.AIR.getDefaultState();
            }
        } else if (dx == 1 && dz == 1) {
            if (this.e11 != null && !this.s11) {
                ExtendedBlockStorage sec = this.e11[y >> 4];
                return (sec != null && sec != Chunk.NULL_BLOCK_STORAGE)
                        ? sec.get(x & 15, y & 15, z & 15) : Blocks.AIR.getDefaultState();
            }
        }
        this.tmpPos.setPos(x, y, z);
        return this.world.getBlockState(this.tmpPos);
    }

    public boolean isAir(int x, int y, int z) {
        return get(x, y, z).getBlock() == Blocks.AIR;
    }
}
