package com.cleanroommc.worldflow.mixin.betternether;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import paulevs.betternether.noise.PermutationTable;

/**
 * Eliminates int-to-double conversion and IEEE-754 {@code / 511.0} division on every
 * {@code PosReal} / {@code NextDouble} call inside BetterNether's Worley noise inner loops
 * via a precomputed exact {@code double[512]} lookup table.
 */
@Mixin(value = PermutationTable.class, remap = false)
public abstract class PermutationTableMixin {

    @Shadow @Final private static char[] table;

    @Shadow public abstract char NextChar();

    @Unique
    private static final double[] WORLDFLOW_REAL = worldflow$buildRealTable();

    @Unique
    private static double[] worldflow$buildRealTable() {
        double[] out = new double[512];
        for (int i = 0; i < 512; i++) {
            out[i] = (double) i / 511.0;
        }
        return out;
    }

    /**
     * @author WorldFlow
     * @reason Use precomputed exact i / 511.0 table instead of dividing per call.
     */
    @Overwrite
    public double NextDouble() {
        return WORLDFLOW_REAL[this.NextChar() & 0x1FF];
    }

    /**
     * @author WorldFlow
     * @reason Use precomputed exact i / 511.0 table instead of dividing per call.
     */
    @Overwrite
    public double PosReal(int x, int y) {
        char[] t = table;
        return WORLDFLOW_REAL[t[(t[x & 0x1FF] + y) & 0x1FF] & 0x1FF];
    }

    /**
     * @author WorldFlow
     * @reason Use precomputed exact i / 511.0 table instead of dividing per call.
     */
    @Overwrite
    public double PosReal(int x, int y, int z) {
        char[] t = table;
        return WORLDFLOW_REAL[t[(t[(t[x & 0x1FF] + y) & 0x1FF] + z) & 0x1FF] & 0x1FF];
    }
}
