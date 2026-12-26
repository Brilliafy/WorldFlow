package com.cleanroommc.worldflow.mixin.bettercaves;

import com.cleanroommc.worldflow.pipeline.compat.bettercaves.BetterCavesScratch;
import com.cleanroommc.worldflow.pipeline.compat.bettercaves.FastCaveCarverAccess;
import com.cleanroommc.worldflow.pipeline.compat.bettercaves.FastNoiseGenAccess;

import com.yungnickyoung.minecraft.bettercaves.noise.FastNoise;
import com.yungnickyoung.minecraft.bettercaves.world.CaveCarverController;
import com.yungnickyoung.minecraft.bettercaves.world.carver.CarverNoiseRange;
import com.yungnickyoung.minecraft.bettercaves.world.carver.ICarver;
import com.yungnickyoung.minecraft.bettercaves.world.carver.cave.CaveCarver;
import com.yungnickyoung.minecraft.bettercaves.world.carver.vanilla.VanillaCaveCarver;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.ChunkPrimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

/**
 * Eliminates NoiseCube/NoiseColumn/NoiseTuple/HashMap/BlockPos allocations in
 * BetterCaves CaveCarverController.carveChunk while preserving exact terrain output.
 */
@Mixin(value = CaveCarverController.class, remap = false)
public abstract class CaveCarverControllerMixin {

    @Shadow private World world;
    @Shadow private VanillaCaveCarver surfaceCaveCarver;
    @Shadow private FastNoise caveRegionController;
    @Shadow private List<CarverNoiseRange> noiseRanges;
    @Shadow private boolean isDebugViewEnabled;
    @Shadow private boolean isOverrideSurfaceDetectionEnabled;
    @Shadow private boolean isSurfaceCavesEnabled;
    @Shadow private boolean isFloodedUndergroundEnabled;

    /**
     * @author WorldFlow
     * @reason Zero-alloc primitive noise cube, MutableBlockPos, cached ocean check, single getBiome per column.
     */
    @Overwrite
    public void carveChunk(ChunkPrimer primer, int chunkX, int chunkZ, int[][] surfaceAltitudes, IBlockState[][] liquidBlocks) {
        List<CarverNoiseRange> ranges = this.noiseRanges;
        int rangeCount = ranges.size();
        if (rangeCount == 0 && !this.isSurfaceCavesEnabled) {
            return;
        }
        boolean shouldCarveVanillaCaves = false;
        boolean[][] vanillaCarvingMask = null;
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        BlockPos.MutableBlockPos mpos = BetterCavesScratch.MUTABLE_POS.get();
        double[][] flatCubes = new double[rangeCount][];
        int[] colStrides = new int[rangeCount];
        int[] numGensArr = new int[rangeCount];
        int[] minYArr = new int[rangeCount];
        boolean floodedEnabled = this.isFloodedUndergroundEnabled && !this.isDebugViewEnabled;
        boolean overrideSurface = this.isOverrideSurfaceDetectionEnabled;
        boolean debugView = this.isDebugViewEnabled;
        World w = this.world;
        FastNoise regionNoise = this.caveRegionController;

        for (int subX = 0; subX < 4; subX++) {
            for (int subZ = 0; subZ < 4; subZ++) {
                int startX = subX << 2;
                int startZ = subZ << 2;
                int endX = startX + 3;
                int endZ = startZ + 3;
                for (int r = 0; r < rangeCount; r++) {
                    flatCubes[r] = null;
                }
                int maxHeight = 0;
                if (!overrideSurface) {
                    for (int x = startX; x < endX; x++) {
                        int[] colAlt = surfaceAltitudes[x];
                        for (int z = startZ; z < endZ; z++) {
                            if (colAlt[z] > maxHeight) maxHeight = colAlt[z];
                        }
                    }
                    for (int r = 0; r < rangeCount; r++) {
                        int ct = ranges.get(r).getCarver().getTopY();
                        if (ct > maxHeight) maxHeight = ct;
                    }
                }
                int startWx = baseX + startX;
                int startWz = baseZ + startZ;

                for (int offsetX = 0; offsetX < 4; offsetX++) {
                    int localX = startX + offsetX;
                    int wx = baseX + localX;
                    int[] colAlt = surfaceAltitudes[localX];
                    IBlockState[] colLiq = liquidBlocks[localX];
                    for (int offsetZ = 0; offsetZ < 4; offsetZ++) {
                        int localZ = startZ + offsetZ;
                        int wz = baseZ + localZ;
                        mpos.setPos(wx, 1, wz);
                        Biome colBiome = w.getBiome(mpos);
                        boolean flooded = floodedEnabled && BetterCavesScratch.isOcean(colBiome);
                        if (flooded) {
                            mpos.setPos(wx + 1, 1, wz);
                            if (!BetterCavesScratch.isOcean(w.getBiome(mpos))) continue;
                            mpos.setPos(wx, 1, wz - 1);
                            if (!BetterCavesScratch.isOcean(w.getBiome(mpos))) continue;
                            mpos.setPos(wx - 1, 1, wz);
                            if (!BetterCavesScratch.isOcean(w.getBiome(mpos))) continue;
                            mpos.setPos(wx, 1, wz + 1);
                            if (!BetterCavesScratch.isOcean(w.getBiome(mpos))) continue;
                        }
                        int surfaceAltitude = colAlt[localZ];
                        IBlockState liquidBlock = colLiq[localZ];
                        float caveRegionNoise = regionNoise.GetNoise(wx, wz);

                        for (int r = 0; r < rangeCount; r++) {
                            CarverNoiseRange range = ranges.get(r);
                            if (!range.contains(caveRegionNoise)) continue;
                            ICarver ic = range.getCarver();
                            if (ic instanceof CaveCarver) {
                                CaveCarver carver = (CaveCarver) ic;
                                int bottomY = carver.getBottomY();
                                int topY = Math.min(surfaceAltitude, carver.getTopY());
                                int mh = maxHeight;
                                if (overrideSurface) {
                                    topY = carver.getTopY();
                                    mh = carver.getTopY();
                                }
                                if (debugView) {
                                    topY = 128;
                                    mh = 128;
                                }
                                double[] cube = flatCubes[r];
                                if (cube == null) {
                                    FastNoiseGenAccess ng = ((FastCaveCarverAccess) carver).wf$getFastNoiseGen();
                                    int ngCount = ng.wf$getNumGenerators();
                                    cube = ng.wf$fillNoiseCube(r, startWx, startWz, 4, bottomY, mh);
                                    flatCubes[r] = cube;
                                    numGensArr[r] = ngCount;
                                    minYArr[r] = bottomY;
                                    colStrides[r] = (mh - bottomY + 1) * ngCount;
                                }
                                int colOffset = ((offsetX << 2) + offsetZ) * colStrides[r];
                                ((FastCaveCarverAccess) carver).wf$carveColumnFast(
                                        primer, localX, localZ, topY, colBiome,
                                        cube, colOffset, minYArr[r], numGensArr[r],
                                        liquidBlock, flooded);
                                break;
                            }
                            if (ic instanceof VanillaCaveCarver) {
                                if (vanillaCarvingMask == null) {
                                    vanillaCarvingMask = new boolean[16][16];
                                }
                                vanillaCarvingMask[localX][localZ] = true;
                                shouldCarveVanillaCaves = true;
                            }
                        }
                    }
                }
            }
        }

        if (shouldCarveVanillaCaves) {
            VanillaCaveCarver carver = null;
            for (int r = 0; r < rangeCount; r++) {
                ICarver ic = ranges.get(r).getCarver();
                if (ic instanceof VanillaCaveCarver) {
                    carver = (VanillaCaveCarver) ic;
                    break;
                }
            }
            if (carver != null) {
                carver.generate(w, chunkX, chunkZ, primer, true, liquidBlocks, vanillaCarvingMask);
            }
        }
        if (this.isSurfaceCavesEnabled) {
            this.surfaceCaveCarver.generate(w, chunkX, chunkZ, primer, false, liquidBlocks);
        }
    }
}
