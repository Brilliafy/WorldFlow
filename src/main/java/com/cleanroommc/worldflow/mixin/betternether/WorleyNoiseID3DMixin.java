package com.cleanroommc.worldflow.mixin.betternether;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import paulevs.betternether.noise.PermutationTable;
import paulevs.betternether.noise.WorleyNoiseID3D;

/**
 * Eliminates all 27 {@code Math.sqrt} calls per {@code WorleyNoiseID3D.GetValue} call by
 * comparing squared distances (strictly monotonic) with exact early-exit cutoffs that skip
 * {@code randY}/{@code randZ} lookups on dead cells. Bit-for-bit identical biome IDs.
 */
@Mixin(value = WorleyNoiseID3D.class, remap = false)
public abstract class WorleyNoiseID3DMixin {

    @Shadow private PermutationTable randX;
    @Shadow private PermutationTable randY;
    @Shadow private PermutationTable randZ;
    @Shadow private PermutationTable ids;
    @Shadow private int maxID;

    /**
     * @author WorldFlow
     * @reason Compare squared distances (0 Math.sqrt vs 27) with exact early-exit cutoffs.
     */
    @Overwrite
    public int GetValue(double x, double y, double z) {
        int px = (int) x;
        int py = (int) y;
        int pz = (int) z;
        x -= (double) px;
        y -= (double) py;
        z -= (double) pz;
        int indexX = px;
        int indexY = py;
        int indexZ = pz;
        double d = 100.0; // 10.0^2
        PermutationTable rx = this.randX;
        PermutationTable ry = this.randY;
        PermutationTable rz = this.randZ;
        for (int i = -1; i < 2; i++) {
            int cx = (px + i) & 0xFF;
            double xi = x - (double) i;
            for (int j = -1; j < 2; j++) {
                int cy = (py + j) & 0xFF;
                double dx = xi - rx.PosReal(cx, -cy);
                double ox = dx * dx;
                if (ox >= d) {
                    continue;
                }
                double yj = y - (double) j;
                for (int k = -1; k < 2; k++) {
                    int cz = (pz + k) & 0xFF;
                    double dy = yj - ry.PosReal(-cz, -cx);
                    double oxy = ox + dy * dy;
                    if (oxy >= d) {
                        continue;
                    }
                    double dz = (z - (double) k) - rz.PosReal(-cx, cy);
                    double nd = oxy + dz * dz;
                    if (nd < d) {
                        d = nd;
                        indexX = cx;
                        indexY = cy;
                        indexZ = cz;
                    }
                }
            }
        }
        return this.ids.PosChar(indexX, indexY, indexZ) % this.maxID;
    }
}
