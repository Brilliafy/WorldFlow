package com.cleanroommc.worldflow.mixin.bettercaves;

import com.cleanroommc.worldflow.pipeline.compat.bettercaves.BetterCavesScratch;
import com.cleanroommc.worldflow.pipeline.compat.bettercaves.FastCavernCarverAccess;
import com.cleanroommc.worldflow.pipeline.compat.bettercaves.FastNoiseGenAccess;

import com.yungnickyoung.minecraft.bettercaves.enums.CavernType;
import com.yungnickyoung.minecraft.bettercaves.noise.NoiseGen;
import com.yungnickyoung.minecraft.bettercaves.world.carver.CarverSettings;
import com.yungnickyoung.minecraft.bettercaves.world.carver.CarverUtils;
import com.yungnickyoung.minecraft.bettercaves.world.carver.cavern.CavernCarver;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.ChunkPrimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Zero-allocation primitive column carving for BetterCaves CavernCarver.
 */
@Mixin(value = CavernCarver.class, remap = false)
public abstract class CavernCarverMixin implements FastCavernCarverAccess {

    @Shadow private CarverSettings settings;
    @Shadow private NoiseGen noiseGen;
    @Shadow private World world;
    @Shadow private CavernType cavernType;
    @Shadow private int bottomY;
    @Shadow private int topY;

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
                                    int colTopY, float smoothAmp, Biome biome,
                                    double[] cube, int colOffset, int minHeight, int numGens,
                                    IBlockState liquidBlock, boolean flooded) {
        if (localX < 0 || localX > 15 || localZ < 0 || localZ > 15) return;
        int botY = this.bottomY;
        if (botY < 0 || botY > 255 || colTopY > 255) return;

        int liquidAlt = this.settings.getLiquidAltitude();
        int topTransitionBoundary = (colTopY -= 2) - 6;
        int bottomTransitionBoundary = botY + 3;
        if (this.cavernType == CavernType.FLOORED) {
            bottomTransitionBoundary = botY < liquidAlt ? liquidAlt + 8 : botY + 7;
        }
        topTransitionBoundary = Math.max(topTransitionBoundary, 1);
        bottomTransitionBoundary = Math.min(bottomTransitionBoundary, 255);

        float baseThreshold = this.settings.getNoiseThreshold();
        boolean replaceGravel = this.settings.isReplaceFloatingGravel();
        boolean debugViz = this.settings.isEnableDebugVisualizer();
        IBlockState debugBlock = debugViz ? this.settings.getDebugBlock() : null;
        int seaLevel = flooded ? this.world.getSeaLevel() : 0;
        World settingsWorld = this.settings.getWorld();
        BlockPos.MutableBlockPos mpos = debugViz ? BetterCavesScratch.MUTABLE_POS.get() : null;
        float topDenom = (float) (topTransitionBoundary - colTopY);
        float botDenom = (float) (bottomTransitionBoundary - botY);

        for (int y = colTopY; y >= botY && (y > liquidAlt || liquidBlock != null); y--) {
            int row = colOffset + (y - minHeight) * numGens;
            float noise = 1.0f;
            for (int i = 0; i < numGens; i++) {
                noise = (float) ((double) noise * cube[row + i]);
            }
            float noiseThreshold = baseThreshold;
            if (y >= topTransitionBoundary) {
                noiseThreshold *= (float) (y - colTopY) / topDenom;
            }
            if (y < bottomTransitionBoundary) {
                noiseThreshold *= (float) (y - botY) / botDenom;
            }
            if (smoothAmp < 1.0f) {
                noiseThreshold *= smoothAmp;
            }
            boolean digBlock = noise < noiseThreshold;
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
