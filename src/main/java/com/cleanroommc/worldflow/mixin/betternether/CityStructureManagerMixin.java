package com.cleanroommc.worldflow.mixin.betternether;

import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import paulevs.betternether.noise.WorleyNoiseOctaved;
import paulevs.betternether.structures.big.BigStructure;
import paulevs.betternether.structures.city.CityStructureManager;

/**
 * Eliminates ~100x-150x redundant 2D Worley evaluations inside both {@code makeCave} triple
 * loops (which previously ran while holding {@code worldflow$bnCityLock}): each axis noise term
 * depends on only 2 of the 3 coordinates, so precomputing 3 small 2D tables produces bit-for-bit
 * identical caves in a fraction of the time.
 */
@Mixin(value = CityStructureManager.class, remap = false)
public abstract class CityStructureManagerMixin {

    @Shadow @Final protected static IBlockState AIR;
    @Shadow @Final protected static IBlockState LAVA;
    @Shadow protected WorleyNoiseOctaved noiseX;

    /**
     * @author WorldFlow
     * @reason Precompute 2D noiseX tables (O(n^2) noise instead of O(n^3)); bit-for-bit identical.
     */
    @Overwrite
    protected void makeCave(int radius, int centerY, BigStructure structure) {
        int bounds = (int) ((double) radius * 1.5);
        int rr = radius * radius;
        int minY = 5 - centerY;
        int lavaH = 31 - centerY;
        int xLen = bounds << 1;
        int yLen = radius - minY;
        int zLen = bounds << 1;
        if (xLen <= 0 || yLen <= 0 || zLen <= 0) {
            return;
        }
        WorleyNoiseOctaved nx = this.noiseX;
        double[] dxNoise = new double[yLen * zLen];
        double[] dyNoise = new double[xLen * zLen];
        double[] dzNoise = new double[yLen * xLen];

        for (int yi = 0; yi < yLen; yi++) {
            int y = minY + yi;
            double y2s = (double) (y * 2) * 0.02;
            int row = yi * zLen;
            for (int zi = 0; zi < zLen; zi++) {
                dxNoise[row + zi] = nx.GetValue(y2s, (double) (zi - bounds) * 0.02) * 20.0;
            }
        }
        for (int xi = 0; xi < xLen; xi++) {
            double xs = (double) (xi - bounds) * 0.02;
            int row = xi * zLen;
            for (int zi = 0; zi < zLen; zi++) {
                dyNoise[row + zi] = nx.GetValue(xs, (double) (zi - bounds) * 0.02) * 20.0;
            }
        }
        for (int yi = 0; yi < yLen; yi++) {
            double ys = (double) (minY + yi) * 0.02;
            int row = yi * xLen;
            for (int xi = 0; xi < xLen; xi++) {
                dzNoise[row + xi] = nx.GetValue(ys, (double) (xi - bounds) * 0.02) * 20.0;
            }
        }

        double rrD = (double) rr;
        IBlockState air = AIR;
        IBlockState lava = LAVA;
        for (int xi = 0; xi < xLen; xi++) {
            int x = xi - bounds;
            double xd = (double) x;
            int dyRow = xi * zLen;
            for (int yi = 0; yi < yLen; yi++) {
                int y = minY + yi;
                int wy = y + centerY - 40;
                double y2d = (double) (y * 2);
                int dxRow = yi * zLen;
                double dzOff = dzNoise[yi * xLen + xi];
                IBlockState fill = wy > lavaH ? air : lava;
                for (int zi = 0; zi < zLen; zi++) {
                    int z = zi - bounds;
                    double dx = xd + dxNoise[dxRow + zi];
                    double xx = dx * dx;
                    if (xx >= rrD) {
                        continue;
                    }
                    double dy = y2d + dyNoise[dyRow + zi];
                    double xxyy = xx + dy * dy;
                    if (xxyy >= rrD) {
                        continue;
                    }
                    double dz = (double) z + dzOff;
                    if (xxyy + dz * dz < rrD) {
                        structure.setBlock(fill, new BlockPos(x, wy, z));
                    }
                }
            }
        }
    }

    /**
     * @author WorldFlow
     * @reason Precompute 2D noiseX tables (O(n^2) noise instead of O(n^3)); bit-for-bit identical.
     */
    @Overwrite
    protected void makeCave(int radius, int centerX, int centerY, int centerZ, BigStructure structure) {
        int bounds = (int) ((double) radius * 1.5);
        int rr = radius * radius;
        int minY = 5 - centerY;
        int lavaH = 31 - centerY;
        int xLen = bounds << 1;
        int yLen = bounds - minY;
        int zLen = bounds << 1;
        if (xLen <= 0 || yLen <= 0 || zLen <= 0) {
            return;
        }
        WorleyNoiseOctaved nx = this.noiseX;
        double[] dxNoise = new double[yLen * zLen];
        double[] dyNoise = new double[xLen * zLen];
        double[] dzNoise = new double[yLen * xLen];

        for (int yi = 0; yi < yLen; yi++) {
            double ys = (double) (minY + yi) * 0.02;
            int row = yi * zLen;
            for (int zi = 0; zi < zLen; zi++) {
                dxNoise[row + zi] = nx.GetValue(ys, (double) (zi - bounds) * 0.02) * 20.0 - 10.0;
            }
        }
        for (int xi = 0; xi < xLen; xi++) {
            double xs = (double) (xi - bounds) * 0.02;
            int row = xi * zLen;
            for (int zi = 0; zi < zLen; zi++) {
                dyNoise[row + zi] = nx.GetValue(xs, (double) (zi - bounds) * 0.02) * 20.0 - 10.0;
            }
        }
        for (int yi = 0; yi < yLen; yi++) {
            double ys = (double) (minY + yi) * 0.02;
            int row = yi * xLen;
            for (int xi = 0; xi < xLen; xi++) {
                dzNoise[row + xi] = nx.GetValue(ys, (double) (xi - bounds) * 0.02) * 20.0 - 10.0;
            }
        }

        double rrD = (double) rr;
        IBlockState air = AIR;
        IBlockState lava = LAVA;
        for (int xi = 0; xi < xLen; xi++) {
            int x = xi - bounds;
            int wx = x + centerX;
            double xd = (double) x;
            int dyRow = xi * zLen;
            for (int yi = 0; yi < yLen; yi++) {
                int y = minY + yi;
                int wy = y + centerY - 40;
                double yd = (double) y;
                int dxRow = yi * zLen;
                double dzOff = dzNoise[yi * xLen + xi];
                IBlockState fill = wy > lavaH ? air : lava;
                for (int zi = 0; zi < zLen; zi++) {
                    int z = zi - bounds;
                    double dx = xd + dxNoise[dxRow + zi];
                    double xx = dx * dx;
                    if (xx >= rrD) {
                        continue;
                    }
                    double dy = yd + dyNoise[dyRow + zi];
                    double xxyy = xx + dy * dy;
                    if (xxyy >= rrD) {
                        continue;
                    }
                    double dz = (double) z + dzOff;
                    if (xxyy + dz * dz < rrD) {
                        structure.setBlock(fill, new BlockPos(wx, wy, z + centerZ));
                    }
                }
            }
        }
    }
}
