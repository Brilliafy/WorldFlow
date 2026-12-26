package com.cleanroommc.worldflow.mixin.yungslaw;

import com.cleanroommc.worldflow.pipeline.compat.YungsLawCache;
import com.yungnickyoung.minecraft.yungslaw.world.BlockGenerator;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.IChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Random;

/**
 * Replaces Yung's Law's per-chunk config parsing, 3x HashSet allocation, 3D int[][][]
 * allocation, and triple-nested World.getBlockState lookups with cached per-dimension
 * sets, a thread-local flat byte[] buffer, and direct Chunk/ExtendedBlockStorage reads.
 */
@Mixin(value = BlockGenerator.class, remap = false)
public abstract class YungsLawBlockGeneratorMixin {

    @Shadow
    private boolean isDimensionWhitelisted(World world) {
        throw new AssertionError();
    }

    /**
     * @author WorldFlow
     * @reason Cache parsed config sets per dimension, reuse flat byte[] buffer per thread,
     *         and read block states directly from Chunk storage arrays.
     */
    @Overwrite
    public void generate(Random random, int chunkX, int chunkZ, World world,
                         IChunkGenerator chunkGenerator, IChunkProvider chunkProvider) {
        if (!(world instanceof WorldServer) || !this.isDimensionWhitelisted(world)) {
            return;
        }
        int dim = world.provider.getDimension();
        YungsLawCache.CachedConfig cfg = YungsLawCache.getConfig(dim);
        int radius = cfg.radius;
        int maxAltitude = cfg.maxAltitude;
        if (maxAltitude <= 0) {
            return;
        }
        int ySize = maxAltitude + radius;
        int side = 16 + (radius << 1);
        int total = side * side * ySize;
        byte[] values = YungsLawCache.getScratch(total);

        int innerXStart = (chunkX << 4) + 8;
        int innerZStart = (chunkZ << 4) + 8;
        int outerXStart = innerXStart - radius;
        int outerZStart = innerZStart - radius;
        int outerXEnd = outerXStart + side;
        int outerZEnd = outerZStart + side;

        int minCx = outerXStart >> 4;
        int maxCx = (outerXEnd - 1) >> 4;
        int minCz = outerZStart >> 4;
        int maxCz = (outerZEnd - 1) >> 4;
        int cxSpan = maxCx - minCx + 1;
        int czSpan = maxCz - minCz + 1;
        Chunk[] chunks = new Chunk[cxSpan * czSpan];
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                chunks[(cz - minCz) * cxSpan + (cx - minCx)] = world.getChunk(cx, cz);
            }
        }

        int strideZ = ySize;
        int strideX = side * ySize;
        int maxYWorld = Math.min(256, ySize);
        boolean anyZero = false;
        byte airClass = cfg.airClass;
        IBlockState lastState = null;
        byte lastClass = airClass;

        for (int x = 0; x < side; x++) {
            int wx = outerXStart + x;
            int cOffX = (wx >> 4) - minCx;
            int lx = wx & 15;
            int xBase = x * strideX;
            for (int z = 0; z < side; z++) {
                int wz = outerZStart + z;
                Chunk chunk = chunks[((wz >> 4) - minCz) * cxSpan + cOffX];
                int lz = wz & 15;
                ExtendedBlockStorage[] arr = chunk != null ? chunk.getBlockStorageArray() : null;
                int xzBase = xBase + z * strideZ;
                for (int y = 0; y < ySize; y++) {
                    byte cls;
                    if (arr == null || y >= maxYWorld || y < 0) {
                        cls = airClass;
                    } else {
                        ExtendedBlockStorage ebs = arr[y >> 4];
                        if (ebs == Chunk.NULL_BLOCK_STORAGE || ebs == null) {
                            cls = airClass;
                        } else {
                            IBlockState state = ebs.get(lx, y & 15, lz);
                            if (state == lastState) {
                                cls = lastClass;
                            } else {
                                cls = YungsLawCache.classifyStateFast(state, cfg);
                                lastState = state;
                                lastClass = cls;
                            }
                        }
                    }
                    values[xzBase + y] = cls;
                    if (cls == 0) {
                        anyZero = true;
                    }
                }
            }
        }

        if (anyZero && radius > 0) {
            // Exact 3-pass separable O(N) 1D sliding-window Chebyshev box dilation (Y -> Z -> X).
            // Mathematically identical to max(|dx|, |dz|, |dy|) <= radius with target bounds
            // ox in [r, 15+r], oz in [r, 15+r], oy in [0, maxAltitude - 1].
            int win = (radius << 1) + 1;
            int dYStrideX = side * maxAltitude;
            int dZStrideX = 16 * maxAltitude;
            byte[] dY = YungsLawCache.getDilationYScratch(side * dYStrideX);
            byte[] dZ = YungsLawCache.getDilationZScratch(side * dZStrideX);
            int[] cnt = YungsLawCache.getDilationCountScratch(maxAltitude);

            // Pass 1: Y-axis sliding window over [0, ySize) -> dY[x, z, oy] for oy in [0, maxAltitude)
            int initYMax = Math.min(radius, ySize - 1);
            for (int x = 0; x < side; x++) {
                int xBase = x * strideX;
                int dYxBase = x * dYStrideX;
                for (int z = 0; z < side; z++) {
                    int xzBase = xBase + z * strideZ;
                    int dYBase = dYxBase + z * maxAltitude;
                    int yCnt = 0;
                    for (int y = 0; y <= initYMax; y++) {
                        if (values[xzBase + y] == 0) {
                            yCnt++;
                        }
                    }
                    for (int oy = 0; oy < maxAltitude; oy++) {
                        dY[dYBase + oy] = (byte) (yCnt > 0 ? 1 : 0);
                        int addY = oy + radius + 1;
                        if (addY < ySize && values[xzBase + addY] == 0) {
                            yCnt++;
                        }
                        int remY = oy - radius;
                        if (remY >= 0 && values[xzBase + remY] == 0) {
                            yCnt--;
                        }
                    }
                }
            }

            // Pass 2: Z-axis sliding window over [0, side) -> dZ[x, iz, oy] for iz in [0, 15]
            for (int x = 0; x < side; x++) {
                int dYxBase = x * dYStrideX;
                int dZxBase = x * dZStrideX;
                java.util.Arrays.fill(cnt, 0, maxAltitude, 0);
                for (int z = 0; z < win; z++) {
                    int b = dYxBase + z * maxAltitude;
                    for (int y = 0; y < maxAltitude; y++) {
                        cnt[y] += dY[b + y];
                    }
                }
                for (int iz = 0; iz < 16; iz++) {
                    int out = dZxBase + iz * maxAltitude;
                    for (int y = 0; y < maxAltitude; y++) {
                        dZ[out + y] = (byte) (cnt[y] > 0 ? 1 : 0);
                    }
                    if (iz < 15) {
                        int addB = dYxBase + (iz + win) * maxAltitude;
                        int remB = dYxBase + iz * maxAltitude;
                        for (int y = 0; y < maxAltitude; y++) {
                            cnt[y] += dY[addB + y] - dY[remB + y];
                        }
                    }
                }
            }

            // Pass 3: X-axis sliding window over [0, side) -> downgrade values[ox, oz, oy] > 1 to 1
            for (int iz = 0; iz < 16; iz++) {
                int izOff = iz * maxAltitude;
                int ozOff = (iz + radius) * strideZ;
                java.util.Arrays.fill(cnt, 0, maxAltitude, 0);
                for (int x = 0; x < win; x++) {
                    int b = x * dZStrideX + izOff;
                    for (int y = 0; y < maxAltitude; y++) {
                        cnt[y] += dZ[b + y];
                    }
                }
                for (int ix = 0; ix < 16; ix++) {
                    int oBase = (ix + radius) * strideX + ozOff;
                    for (int y = 0; y < maxAltitude; y++) {
                        if (cnt[y] > 0 && values[oBase + y] > 1) {
                            values[oBase + y] = 1;
                        }
                    }
                    if (ix < 15) {
                        int addB = (ix + win) * dZStrideX + izOff;
                        int remB = ix * dZStrideX + izOff;
                        for (int y = 0; y < maxAltitude; y++) {
                            cnt[y] += dZ[addB + y] - dZ[remB + y];
                        }
                    }
                }
            }
        }

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        boolean oreDel = cfg.enableOreDeletion;
        IBlockState hardBlock = cfg.hardBlock;
        com.cleanroommc.worldflow.pipeline.ProtoChunk centerProto =
                com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getCenterProto(world);
        for (int x = radius; x < 16 + radius; x++) {
            int wx = x + outerXStart;
            int xBase = x * strideX;
            int cOffX = (wx >> 4) - minCx;
            for (int z = radius; z < 16 + radius; z++) {
                int wz = z + outerZStart;
                int xzBase = xBase + z * strideZ;
                Chunk chunk = chunks[((wz >> 4) - minCz) * cxSpan + cOffX];
                boolean isCenter = centerProto != null && chunk == centerProto.getChunk();
                ExtendedBlockStorage[] writeArr = (!isCenter && chunk != null
                        && !com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.hasStagedOverlayForChunk(wx >> 4, wz >> 4))
                        ? chunk.getBlockStorageArray() : null;
                int lx = wx & 15;
                int lz = wz & 15;
                for (int y = 0; y < maxAltitude; y++) {
                    byte v = values[xzBase + y];
                    if (oreDel) {
                        if (v == 3) {
                            pos.setPos(wx, y, wz);
                            IBlockState filler = chunk != null
                                    ? chunk.getBiome(pos, world.getBiomeProvider()).fillerBlock
                                    : world.getBiome(pos).fillerBlock;
                            if (isCenter) {
                                centerProto.setBlockState(pos, filler);
                            } else {
                                if (writeArr != null) {
                                    ExtendedBlockStorage ebs = writeArr[y >> 4];
                                    if (ebs != null && ebs != Chunk.NULL_BLOCK_STORAGE
                                            && ebs.get(lx, y & 15, lz) == filler) {
                                        continue;
                                    }
                                }
                                world.setBlockState(pos, filler);
                            }
                        }
                    } else if (v == 2) {
                        pos.setPos(wx, y, wz);
                        if (isCenter) {
                            centerProto.setBlockState(pos, hardBlock);
                        } else {
                            if (writeArr != null) {
                                ExtendedBlockStorage ebs = writeArr[y >> 4];
                                if (ebs != null && ebs != Chunk.NULL_BLOCK_STORAGE
                                        && ebs.get(lx, y & 15, lz) == hardBlock) {
                                    continue;
                                }
                            }
                            world.setBlockState(pos, hardBlock);
                        }
                    }
                }
            }
        }
    }
}
