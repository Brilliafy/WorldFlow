package com.cleanroommc.worldflow.mixin.dimstack;

import cd4017be.dimstack.api.util.NoiseField;
import net.minecraft.world.gen.NoiseGenerator;
import net.minecraft.world.gen.NoiseGeneratorOctaves;
import net.minecraft.world.gen.NoiseGeneratorPerlin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.IdentityHashMap;

/**
 * VerticallyStackedDimensions' NoiseField reuses a single {@code double[][] fieldBuffers} across
 * all callers. Stores {@code fieldBuffers} in a per-thread reusable table (zero lock, zero race).
 * Uses {@code @Overwrite} instead of array-field {@code @Redirect} because Mixin rejects
 * {@code PUTFIELD}/{@code GETFIELD} redirects on array-typed fields.
 */
@Mixin(value = NoiseField.class, remap = false)
public abstract class NoiseFieldMixin {

    @Shadow @Final public double hScale;
    @Shadow @Final public double vScale;
    @Shadow @Final public int hGrid;
    @Shadow @Final public int vGrid;
    @Shadow public NoiseGenerator gen;
    @Shadow private int[] ranges;

    @Unique
    private static final ThreadLocal<IdentityHashMap<Object, double[][]>> worldflow$buffers =
            ThreadLocal.withInitial(IdentityHashMap::new);

    /**
     * @author WorldFlow
     * @reason Use per-thread fieldBuffers table instead of shared mutable instance array.
     */
    @Overwrite
    public void prepareFor(int x, int z) {
        double hScale = this.hScale;
        double yScale = this.vScale;
        int g = this.hGrid;
        int dh = g == 1 ? 16 : 16 / g + 1;
        x = (x << 4) / g;
        z = (z << 4) / g;
        boolean flat = this.vGrid <= 0;
        int[] ranges = this.ranges;
        if (ranges == null) {
            return;
        }
        int l = ranges.length >> (flat ? 0 : 1);
        IdentityHashMap<Object, double[][]> map = worldflow$buffers.get();
        double[][] fields = map.get(this);
        if (fields == null || fields.length != l) {
            fields = new double[l][];
            map.put(this, fields);
        }
        for (int i = 0; i < l; ++i) {
            double[] f = fields[i];
            if (flat) {
                int y = ranges[i];
                if (this.gen instanceof NoiseGeneratorOctaves) {
                    f = ((NoiseGeneratorOctaves) this.gen).generateNoiseOctaves(f, x, y, z, dh, 1, dh, hScale, yScale, hScale);
                } else if (this.gen instanceof NoiseGeneratorPerlin) {
                    f = ((NoiseGeneratorPerlin) this.gen).getRegion(f, x, z, dh, dh, hScale, hScale, yScale);
                } else if (f == null) {
                    f = new double[dh * dh];
                }
            } else {
                int y = ranges[i << 1];
                int dy = ranges[i << 1 | 1] - y;
                if (this.gen instanceof NoiseGeneratorOctaves) {
                    f = ((NoiseGeneratorOctaves) this.gen).generateNoiseOctaves(f, x, y, z, dh, dy, dh, hScale, yScale, hScale);
                } else if (f == null) {
                    f = new double[dh * dh * dy];
                }
            }
            fields[i] = f;
        }
    }

    /**
     * @author WorldFlow
     * @reason Read from per-thread fieldBuffers table instead of shared mutable instance array.
     */
    @Overwrite
    public double[] getField(int i) {
        double[][] fields = worldflow$buffers.get().get(this);
        return fields != null ? fields[i] : null;
    }
}
