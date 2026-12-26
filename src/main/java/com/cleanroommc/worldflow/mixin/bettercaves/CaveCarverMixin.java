package com.cleanroommc.worldflow.mixin.bettercaves;

import com.cleanroommc.worldflow.pipeline.compat.bettercaves.BetterCavesScratch;
import com.cleanroommc.worldflow.pipeline.compat.bettercaves.FastCaveCarverAccess;
import com.cleanroommc.worldflow.pipeline.compat.bettercaves.FastNoiseGenAccess;

import com.yungnickyoung.minecraft.bettercaves.noise.NoiseGen;
import com.yungnickyoung.minecraft.bettercaves.world.carver.CarverSettings;
import com.yungnickyoung.minecraft.bettercaves.world.carver.CarverUtils;
import com.yungnickyoung.minecraft.bettercaves.world.carver.cave.CaveCarver;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.ChunkPrimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Zero-allocation primitive column carving for BetterCaves CaveCarver.
 * Eliminates HashMap<Integer, Float> thresholds (256/chunk) and per-Y BlockPos churn.
 */
@Mixin(value = CaveCarver.class, remap = false)
public abstract class CaveCarverMixin implements FastCaveCarverAccess {

    @Shadow private CarverSettings settings;
    @Shadow private NoiseGen noiseGen;
    @Shadow private World world;
    @Shadow private int surfaceCutoff;
    @Shadow private int bottomY;
    @Shadow private int topY;
    @Shadow private boolean enableYAdjust;
    @Shadow private float yAdjustF1;
    @Shadow private float yAdjustF2;

    @Unique private volatile NoiseGen wf$fallbackNoiseGen;

    @Override
    public FastNoiseGenAccess wf$getFastNoiseGen() {
        NoiseGen ng = this.noiseGen;
        if (ng != null) {
            return (FastNoiseGenAccess) ng;
        }
        NoiseGen fb = this.wf$fallbackNoiseGen;
        if (fb == null) {
            synchronized (this) {
                fb = this.wf$fallbackNoiseGen;
                if (fb == null) {
                    // NoiseThreader nulls out noiseGen in <init> TAIL; create our own zero-alloc instance.
                    fb = new NoiseGen(this.settings.getWorld(), this.settings.isFastNoise(),
                            this.settings.getNoiseSettings(), this.settings.getNumGens(),
                            this.settings.getyCompression(), this.settings.getXzCompression());
                    this.wf$fallbackNoiseGen = fb;
                }
            }
        }
        return (FastNoiseGenAccess) fb;
    }

    @Override
    public void wf$carveColumnFast(ChunkPrimer primer, int localX, int localZ,
                                    int colTopY, Biome biome,
                                    double[] cube, int colOffset, int minHeight, int numGens,
                                    IBlockState liquidBlock, boolean flooded) {
        if (localX < 0 || localX > 15 || localZ < 0 || localZ > 15) return;
        int botY = this.bottomY;
        if (botY < 0 || botY > 255 || colTopY < 0 || colTopY > 255) return;

        int transitionBoundary = colTopY - this.surfaceCutoff;
        if (transitionBoundary < 1) transitionBoundary = 1;

        float baseThreshold = this.settings.getNoiseThreshold();
        float[] thresholds = BetterCavesScratch.THRESHOLDS.get();
        float invSpan = colTopY != transitionBoundary ? 0.3f / (float) (colTopY - transitionBoundary) : 0.0f;
        for (int y = botY; y <= colTopY; y++) {
            float t = baseThreshold;
            if (y >= transitionBoundary) {
                t *= 1.0f + (float) (y - transitionBoundary) * invSpan;
            }
            thresholds[y] = t;
        }

        if (this.enableYAdjust) {
            float f1 = this.yAdjustF1;
            float f2 = this.yAdjustF2;
            double omf1 = 1.0f - f1;
            double omf2 = 1.0f - f2;
            for (int realY = colTopY; realY >= botY; realY--) {
                double th = thresholds[realY];
                int row = colOffset + (realY - minHeight) * numGens;
                boolean valid = true;
                for (int i = 0; i < numGens; i++) {
                    if (cube[row + i] < th) {
                        valid = false;
                        break;
                    }
                }
                if (!valid) continue;
                if (realY < colTopY) {
                    int above = row + numGens;
                    for (int i = 0; i < numGens; i++) {
                        cube[above + i] = omf1 * cube[above + i] + (double) f1 * cube[row + i];
                    }
                }
                if (realY < colTopY - 1) {
                    int twoAbove = row + (numGens << 1);
                    for (int i = 0; i < numGens; i++) {
                        cube[twoAbove + i] = omf2 * cube[twoAbove + i] + (double) f2 * cube[row + i];
                    }
                }
            }
        }

        int liquidAlt = this.settings.getLiquidAltitude();
        boolean replaceGravel = this.settings.isReplaceFloatingGravel();
        boolean debugViz = this.settings.isEnableDebugVisualizer();
        IBlockState debugBlock = debugViz ? this.settings.getDebugBlock() : null;
        int seaLevel = flooded ? this.world.getSeaLevel() : 0;
        World settingsWorld = this.settings.getWorld();
        BlockPos.MutableBlockPos mpos = debugViz ? BetterCavesScratch.MUTABLE_POS.get() : null;

        for (int y = colTopY; y >= botY && (y > liquidAlt || liquidBlock != null); y--) {
            double th = thresholds[y];
            int row = colOffset + (y - minHeight) * numGens;
            boolean digBlock = true;
            for (int i = 0; i < numGens; i++) {
                if (cube[row + i] < th) {
                    digBlock = false;
                    break;
                }
            }
            if (debugViz) {
                mpos.setPos(localX, y, localZ);
                CarverUtils.debugDigBlock(primer, mpos, debugBlock, digBlock);
            } else if (digBlock) {
                IBlockState airState = (flooded && y < seaLevel) ? BetterCavesScratch.WATER : BetterCavesScratch.AIR;
                BetterCavesScratch.digBlockFast(settingsWorld, primer, localX, y, localZ,
                        biome, airState, liquidBlock, liquidAlt, replaceGravel);
            }
        }
    }
}
