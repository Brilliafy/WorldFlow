package com.cleanroommc.worldflow.mixin.quark;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import vazkii.quark.world.feature.RevampStoneGen;
import vazkii.quark.world.world.MultiChunkFeatureGenerator;
import vazkii.quark.world.world.StoneInfoBasedGenerator;

import java.util.Random;
import java.util.function.Supplier;

/**
 * Inverts Quark's {@link StoneInfoBasedGenerator#generateChunkPart} sphere check so integer
 * bounding-box clipping and {@code distanceSq < r^2} run BEFORE any block lookup, and reads
 * candidate positions through a RYOW-safe 2x2 {@link ExtendedBlockStorage} stencil.
 * Covers Basalt, Marble, Limestone, Jasper, and Slate generators.
 */
@Mixin(value = StoneInfoBasedGenerator.class, remap = false)
public abstract class QuarkStoneInfoBasedGeneratorMixin extends MultiChunkFeatureGenerator {

    @Shadow @Final public Supplier<RevampStoneGen.StoneInfo> infoSupplier;
    @Shadow @Final private IBlockState state;

    /**
     * @author WorldFlow
     * @reason Clip to sphere bbox, test dx^2+dy^2+dz^2 < r^2 before getBlockState, eliminate BlockPos/lambda churn.
     */
    @Overwrite
    public void generateChunkPart(BlockPos src, Random random, int chunkX, int chunkZ, World world) {
        RevampStoneGen.StoneInfo info = this.infoSupplier.get();
        int r = info.clusterSize;
        if (r <= 0) {
            return;
        }
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        if (this.shouldOffset()) {
            baseX += 8;
            baseZ += 8;
        }
        int sx = src.getX();
        int sy = src.getY();
        int sz = src.getZ();

        int minX = Math.max(baseX, sx - r + 1);
        int maxX = Math.min(baseX + 15, sx + r - 1);
        if (minX > maxX) {
            return;
        }
        int minZ = Math.max(baseZ, sz - r + 1);
        int maxZ = Math.min(baseZ + 15, sz + r - 1);
        if (minZ > maxZ) {
            return;
        }
        int minY = Math.max(Math.max(1, info.lowerBound - r), sy - r + 1);
        int maxY = Math.min(Math.min(255, info.upperBound + r), sy + r); // exclusive
        if (minY >= maxY) {
            return;
        }

        long r2 = (long) r * (long) r;
        IBlockState targetState = this.state;
        ThreadLocalWorldView.GenerationWorkerContext ctx = ThreadLocalWorldView.getContext();
        IChunkProvider cp = world.getChunkProvider();
        int c0x = minX >> 4;
        int c0z = minZ >> 4;
        Chunk ch00 = cp.getLoadedChunk(c0x, c0z);
        Chunk ch10 = cp.getLoadedChunk(c0x + 1, c0z);
        Chunk ch01 = cp.getLoadedChunk(c0x, c0z + 1);
        Chunk ch11 = cp.getLoadedChunk(c0x + 1, c0z + 1);
        ExtendedBlockStorage[] e00 = ch00 != null ? ch00.getBlockStorageArray() : null;
        ExtendedBlockStorage[] e10 = ch10 != null ? ch10.getBlockStorageArray() : null;
        ExtendedBlockStorage[] e01 = ch01 != null ? ch01.getBlockStorageArray() : null;
        ExtendedBlockStorage[] e11 = ch11 != null ? ch11.getBlockStorageArray() : null;
        boolean s00 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(c0x, c0z));
        boolean s10 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(c0x + 1, c0z));
        boolean s01 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(c0x, c0z + 1));
        boolean s11 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(c0x + 1, c0z + 1));

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            long dx = x - sx;
            long dx2 = dx * dx;
            int cdx = (x >> 4) - c0x;
            for (int y = minY; y < maxY; y++) {
                long dy = y - sy;
                long dx2y2 = dx2 + dy * dy;
                if (dx2y2 >= r2) {
                    continue;
                }
                int secIdx = y >> 4;
                int ly = y & 15;
                for (int z = minZ; z <= maxZ; z++) {
                    long dz = z - sz;
                    if (dx2y2 + dz * dz >= r2) {
                        continue;
                    }
                    int cdz = (z >> 4) - c0z;
                    IBlockState cur;
                    if ((cdx | cdz) == 0 && e00 != null && !s00) {
                        ExtendedBlockStorage sec = e00[secIdx];
                        cur = (sec != null && sec != Chunk.NULL_BLOCK_STORAGE) ? sec.get(x & 15, ly, z & 15) : Blocks.AIR.getDefaultState();
                    } else if (cdx == 1 && cdz == 0 && e10 != null && !s10) {
                        ExtendedBlockStorage sec = e10[secIdx];
                        cur = (sec != null && sec != Chunk.NULL_BLOCK_STORAGE) ? sec.get(x & 15, ly, z & 15) : Blocks.AIR.getDefaultState();
                    } else if (cdx == 0 && cdz == 1 && e01 != null && !s01) {
                        ExtendedBlockStorage sec = e01[secIdx];
                        cur = (sec != null && sec != Chunk.NULL_BLOCK_STORAGE) ? sec.get(x & 15, ly, z & 15) : Blocks.AIR.getDefaultState();
                    } else if (cdx == 1 && cdz == 1 && e11 != null && !s11) {
                        ExtendedBlockStorage sec = e11[secIdx];
                        cur = (sec != null && sec != Chunk.NULL_BLOCK_STORAGE) ? sec.get(x & 15, ly, z & 15) : Blocks.AIR.getDefaultState();
                    } else {
                        pos.setPos(x, y, z);
                        cur = world.getBlockState(pos);
                    }
                    if (cur.getBlock() == Blocks.STONE) {
                        pos.setPos(x, y, z);
                        world.setBlockState(pos, targetState, 0);
                        if (ctx != null) {
                            long key = ChunkPos.asLong(x >> 4, z >> 4);
                            if (cdx == 0 && cdz == 0) {
                                s00 = ctx.hasStagedOverlayForChunk(key);
                            } else if (cdx == 1 && cdz == 0) {
                                s10 = ctx.hasStagedOverlayForChunk(key);
                            } else if (cdx == 0 && cdz == 1) {
                                s01 = ctx.hasStagedOverlayForChunk(key);
                            } else if (cdx == 1 && cdz == 1) {
                                s11 = ctx.hasStagedOverlayForChunk(key);
                            }
                        }
                    }
                }
            }
        }
    }
}
