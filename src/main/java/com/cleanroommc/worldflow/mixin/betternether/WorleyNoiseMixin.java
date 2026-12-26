package com.cleanroommc.worldflow.mixin.betternether;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import paulevs.betternether.noise.PermutationTable;
import paulevs.betternether.noise.WorleyNoise;

/**
 * Eliminates 8 of 9 {@code Math.sqrt} calls per 2D Worley octave (72 fewer sqrt calls per
 * {@code WorleyNoiseIDDistorted3D.GetValue}) by tracking minimum squared distance with an
 * early {@code ox >= d} cutoff and taking {@code Math.sqrt(d)} once at return.
 */
@Mixin(value = WorleyNoise.class, remap = false)
public abstract class WorleyNoiseMixin {

    @Shadow private PermutationTable randX;
    @Shadow private PermutationTable randY;

    /**
     * @author WorldFlow
     * @reason Single Math.sqrt at return instead of 9 inside the 3x3 loop; exact identical output.
     */
    @Overwrite
    public double GetValue(double x, double y) {
        int px = (int) x;
        int py = (int) y;
        x -= (double) px;
        y -= (double) py;
        double d = 100.0; // 10.0^2
        PermutationTable rx = this.randX;
        PermutationTable ry = this.randY;
        for (int i = -1; i < 2; i++) {
            int cx = (px + i) & 0xFF;
            double xi = x - (double) i;
            for (int j = -1; j < 2; j++) {
                int cy = (py + j) & 0xFF;
                double dx = xi - rx.PosReal(cx, cy);
                double ox = dx * dx;
                if (ox >= d) {
                    continue;
                }
                double dy = (y - (double) j) - ry.PosReal(-cy, -cx);
                double nd = ox + dy * dy;
                if (nd < d) {
                    d = nd;
                }
            }
        }
        return Math.sqrt(d);
    }
}
