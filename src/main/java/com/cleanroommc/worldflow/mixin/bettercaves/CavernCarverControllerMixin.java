package com.cleanroommc.worldflow.mixin.bettercaves;

import com.cleanroommc.worldflow.pipeline.compat.bettercaves.BetterCavesScratch;
import com.cleanroommc.worldflow.pipeline.compat.bettercaves.FastCavernCarverAccess;
import com.cleanroommc.worldflow.pipeline.compat.bettercaves.FastNoiseGenAccess;

import com.yungnickyoung.minecraft.bettercaves.noise.FastNoise;
import com.yungnickyoung.minecraft.bettercaves.world.CavernCarverController;
import com.yungnickyoung.minecraft.bettercaves.world.carver.CarverNoiseRange;
import com.yungnickyoung.minecraft.bettercaves.world.carver.cavern.CavernCarver;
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
 * BetterCaves CavernCarverController.carveChunk while preserving exact terrain output.
 */
@Mixin(value = CavernCarverController.class, remap = false)
public abstract class CavernCarverControllerMixin {

    @Shadow private World world;
    @Shadow private FastNoise cavernRegionController;
    @Shadow private List<CarverNoiseRange> noiseRanges;
    @Shadow private boolean isDebugViewEnabled;
    @Shadow private boolean isOverrideSurfaceDetectionEnabled;
    @Shadow private boolean isFloodedUndergroundEnabled;

    /**
     * @author WorldFlow
     * @reason Zero-alloc primitive noise cube, MutableBlockPos, cached ocean check, single getBiome per column.
     */
    @Overwrite
    public void carveChunk(ChunkPrimer primer, int chunkX, int chunkZ, int[][] surfaceAltitudes, IBlockState[][] liquidBlocks) {
        List<CarverNoiseRange> ranges = this.noiseRanges;
        int rangeCount = ranges.size();
        if (rangeCount == 0) {
            return;
        }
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
        FastNoise regionNoise = this.cavernRegionController;
        boolean flooded = false;
        float smoothAmpFactor = 1.0f;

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
                        if (floodedEnabled) {
                            flooded = BetterCavesScratch.isOcean(colBiome);
                            smoothAmpFactor = BetterCavesScratch.biomeDistanceFactorFast(w, wx, wz, 2, !flooded);
                            if (smoothAmpFactor <= 0.0f) continue;
                        }
                        int surfaceAltitude = colAlt[localZ];
                        IBlockState liquidBlock = colLiq[localZ];
                        float cavernRegionNoise = regionNoise.GetNoise(wx, wz);

                        for (int r = 0; r < rangeCount; r++) {
                            CarverNoiseRange range = ranges.get(r);
                            if (!range.contains(cavernRegionNoise)) continue;
                            CavernCarver carver = (CavernCarver) range.getCarver();
                            int bottomY = carver.getBottomY();
                            int topY = debugView ? carver.getTopY() : Math.min(surfaceAltitude, carver.getTopY());
                            int mh = maxHeight;
                            if (overrideSurface) {
                                topY = carver.getTopY();
                                mh = carver.getTopY();
                            }
                            float smoothAmp = range.getSmoothAmp(cavernRegionNoise) * smoothAmpFactor;
                            double[] cube = flatCubes[r];
                            if (cube == null) {
                                FastNoiseGenAccess ng = ((FastCavernCarverAccess) carver).wf$getFastNoiseGen();
                                int ngCount = ng.wf$getNumGenerators();
                                cube = ng.wf$fillNoiseCube(r, startWx, startWz, 4, bottomY, mh);
                                flatCubes[r] = cube;
                                numGensArr[r] = ngCount;
                                minYArr[r] = bottomY;
                                colStrides[r] = (mh - bottomY + 1) * ngCount;
                            }
                            int colOffset = ((offsetX << 2) + offsetZ) * colStrides[r];
                            ((FastCavernCarverAccess) carver).wf$carveColumnFast(
                                    primer, localX, localZ, topY, smoothAmp, colBiome,
                                    cube, colOffset, minYArr[r], numGensArr[r],
                                    liquidBlock, flooded);
                            break;
                        }
                    }
                }
            }
        }
    }
}
