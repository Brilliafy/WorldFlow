package com.cleanroommc.worldflow.mixin.bettercaves;

import com.cleanroommc.worldflow.pipeline.compat.bettercaves.BetterCavesScratch;
import com.cleanroommc.worldflow.pipeline.compat.bettercaves.FastNoiseGenAccess;

import com.yungnickyoung.minecraft.bettercaves.config.BCSettings;
import com.yungnickyoung.minecraft.bettercaves.noise.INoiseLibrary;
import com.yungnickyoung.minecraft.bettercaves.noise.NoiseGen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

/**
 * Zero-allocation primitive bilinear noise cube sampler for BetterCaves NoiseGen.
 * Eliminates NoiseCube, NoiseColumn, NoiseTuple, ArrayList<Double>, HashMap, and Vector3f churn.
 */
@Mixin(value = NoiseGen.class, remap = false)
public abstract class NoiseGenMixin implements FastNoiseGenAccess {

    @Shadow private int numGenerators;
    @Shadow private float yCompression;
    @Shadow private float xzCompression;
    @Shadow private List<INoiseLibrary> listNoiseGens;

    @Override
    public int wf$getNumGenerators() {
        return this.numGenerators;
    }

    @Override
    public double[] wf$fillNoiseCube(int slot, int startX, int startZ, int subChunkSize, int minHeight, int maxHeight) {
        int ng = this.numGenerators;
        int endX = startX + subChunkSize - 1;
        int endZ = startZ + subChunkSize - 1;
        int yCount = maxHeight - minHeight + 1;
        int colStride = yCount * ng;
        int total = subChunkSize * subChunkSize * colStride;
        double[] buf = BetterCavesScratch.ensureCubeBuffer(slot, total);

        float xzComp = this.xzCompression;
        float yComp = this.yCompression;
        int last = subChunkSize - 1;

        wf$sampleCorner(buf, 0, colStride, startX, startZ, minHeight, maxHeight, ng, xzComp, yComp);
        wf$sampleCorner(buf, last * colStride, colStride, startX, endZ, minHeight, maxHeight, ng, xzComp, yComp);
        wf$sampleCorner(buf, (last * subChunkSize) * colStride, colStride, endX, startZ, minHeight, maxHeight, ng, xzComp, yComp);
        wf$sampleCorner(buf, (last * subChunkSize + last) * colStride, colStride, endX, endZ, minHeight, maxHeight, ng, xzComp, yComp);

        float[] startCoeffs = BCSettings.START_COEFFS;
        float[] endCoeffs = BCSettings.END_COEFFS;

        int c00 = 0;
        int c01 = last * colStride;
        int c10 = (last * subChunkSize) * colStride;
        int c11 = (last * subChunkSize + last) * colStride;

        for (int x = 1; x < last; x++) {
            double sc = startCoeffs[x];
            double ec = endCoeffs[x];
            int dst0 = (x * subChunkSize) * colStride;
            int dst1 = dst0 + c01;
            for (int k = 0; k < colStride; k++) {
                buf[dst0 + k] = buf[c00 + k] * sc + buf[c10 + k] * ec;
                buf[dst1 + k] = buf[c01 + k] * sc + buf[c11 + k] * ec;
            }
        }

        for (int x = 0; x < subChunkSize; x++) {
            int row0 = (x * subChunkSize) * colStride;
            int row1 = row0 + c01;
            for (int z = 1; z < last; z++) {
                double sc = startCoeffs[z];
                double ec = endCoeffs[z];
                int dst = row0 + z * colStride;
                for (int k = 0; k < colStride; k++) {
                    buf[dst + k] = buf[row0 + k] * sc + buf[row1 + k] * ec;
                }
            }
        }
        return buf;
    }

    private void wf$sampleCorner(double[] buf, int base, int colStride,
                                 int wx, int wz, int minHeight, int maxHeight,
                                 int ng, float xzComp, float yComp) {
        float fx = wx * xzComp;
        float fz = wz * xzComp;
        for (int g = 0; g < ng; g++) {
            INoiseLibrary gen = this.listNoiseGens.get(g);
            int idx = base + g;
            for (int y = minHeight; y <= maxHeight; y++) {
                buf[idx] = gen.GetNoise(fx, y * yComp, fz);
                idx += ng;
            }
        }
    }
}
