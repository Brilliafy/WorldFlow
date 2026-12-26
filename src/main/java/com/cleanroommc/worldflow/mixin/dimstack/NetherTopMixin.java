package com.cleanroommc.worldflow.mixin.dimstack;

import cd4017be.dimstack.api.TerrainGeneration;
import cd4017be.dimstack.api.util.NoiseField;
import cd4017be.dimstack.worldgen.NetherTop;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkPrimer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Random;

/**
 * VerticallyStackedDimensions' {@code NetherTop} reuses 7 mutable {@code double[]} scratch
 * buffers ({@code pr, ssr, gvr, p3r, ar, br, buffer}) across all callers on the same instance.
 * Moves them into a per-thread reusable scratch holder (zero lock, zero race).
 */
@Mixin(value = NetherTop.class, remap = false)
public abstract class NetherTopMixin {

    @Shadow @Final private IBlockState main;
    @Shadow @Final private IBlockState liquid;
    @Shadow @Final private IBlockState sand1B;
    @Shadow @Final private IBlockState sand1;
    @Shadow @Final private IBlockState sand2B;
    @Shadow @Final private IBlockState sand2;
    @Shadow @Final private int minY;
    @Shadow @Final private int maxY;
    @Shadow @Final private int lakeLvl;
    @Shadow @Final private int sandLvl;
    @Shadow private double[] vWaves;
    @Shadow private int fieldSize;
    @Shadow private int fieldOfs;

    @Unique
    private static final ThreadLocal<double[][]> worldflow$scratch =
            ThreadLocal.withInitial(() -> new double[7][]);

    /**
     * @author WorldFlow
     * @reason Use per-thread scratch arrays instead of shared mutable instance arrays.
     */
    @Overwrite
    public void generate(World world, ChunkPrimer cp, int cx, int cz, TerrainGeneration cfg) {
        double[][] s = worldflow$scratch.get();
        int ox = cx * 4;
        int oy = this.fieldOfs;
        int oz = cz * 4;
        int nx = 5;
        int ny = this.fieldSize;
        int nz = 5;
        int needed = nx * ny * nz;
        double[] data = s[0];
        if (data == null || data.length < needed) {
            data = new double[needed];
            s[0] = data;
        }
        double[] pr = cfg.perlin.generateNoiseOctaves(s[1], ox, oy, oz, nx, ny, nz, 8.555150000000001, 34.2206, 8.555150000000001);
        double[] ar = cfg.l_perlin1.generateNoiseOctaves(s[2], ox, oy, oz, nx, ny, nz, 684.412, 2053.236, 684.412);
        double[] br = cfg.l_perlin2.generateNoiseOctaves(s[3], ox, oy, oz, nx, ny, nz, 684.412, 2053.236, 684.412);
        s[1] = pr;
        s[2] = ar;
        s[3] = br;
        double[] waves = this.vWaves;
        int idx = 0;
        for (int x = 0; x < nx; ++x) {
            for (int z = 0; z < nz; ++z) {
                for (int y = 0; y < ny; ++y) {
                    double a = ar[idx] / 512.0;
                    double b = br[idx] / 512.0;
                    double weight = (pr[idx] / 10.0 + 1.0) / 2.0;
                    double val = weight < 0.0 ? a : (weight > 1.0 ? b : a + (b - a) * weight);
                    data[idx++] = val - waves[y];
                }
            }
        }
        IBlockState mainState = this.main;
        IBlockState liquidState = this.liquid;
        int msl = this.lakeLvl;
        NoiseField.interpolate3D(data, 4, 8, this.fieldOfs * 8, this.minY, this.maxY,
                (x, y, z, f) -> cp.setBlockState(x, y, z, f > 0.0 ? mainState : (y < msl ? liquidState : null)));
        this.buildSurfaces(cx, cz, cp, cfg);
    }

    /**
     * @author WorldFlow
     * @reason Use per-thread scratch arrays instead of shared mutable instance arrays.
     */
    @Overwrite
    public void buildSurfaces(int chunkX, int chunkZ, ChunkPrimer primer, TerrainGeneration cfg) {
        double[][] s = worldflow$scratch.get();
        int msl = this.sandLvl;
        double[] ssr = cfg.perlin2.generateNoiseOctaves(s[4], chunkX * 16, chunkZ * 16, 128, 16, 16, 1, 0.03125, 0.03125, 1.0);
        double[] gvr = cfg.perlin2.generateNoiseOctaves(s[5], chunkX * 16, 237, chunkZ * 16, 16, 1, 16, 0.03125, 1.0, 0.03125);
        double[] p3r = cfg.perlin3.generateNoiseOctaves(s[6], chunkX * 16, chunkZ * 16, 0, 16, 16, 1, 0.0625, 0.0625, 0.0625);
        s[4] = ssr;
        s[5] = gvr;
        s[6] = p3r;
        Random rand = cfg.rand;
        IBlockState air = Blocks.AIR.getDefaultState();
        IBlockState mainState = this.main;
        IBlockState liquidState = this.liquid;
        IBlockState sand1State = this.sand1;
        IBlockState sand1BState = this.sand1B;
        IBlockState sand2State = this.sand2;
        IBlockState sand2BState = this.sand2B;
        int y1 = this.maxY - 1;
        int y0 = this.minY;
        for (int z = 0; z < 16; ++z) {
            for (int x = 0; x < 16; ++x) {
                boolean genSs = ssr[z + x * 16] + rand.nextDouble() * 0.2 > 0.0;
                boolean genGv = gvr[z + x * 16] + rand.nextDouble() * 0.2 > 0.0;
                int thick = (int) (p3r[z + x * 16] / 3.0 + 3.0 + rand.nextDouble() * 0.25);
                int str = -1;
                IBlockState stateT = mainState;
                IBlockState stateB = mainState;
                for (int y = y1; y >= y0; --y) {
                    IBlockState state = primer.getBlockState(x, y, z);
                    if (state.getBlock() != null && state.getMaterial() != Material.AIR) {
                        if (state != mainState) continue;
                        if (str == -1) {
                            if (thick <= 0) {
                                stateT = air;
                                stateB = mainState;
                            } else if (y >= msl - 4 && y <= msl + 1) {
                                stateT = mainState;
                                stateB = mainState;
                                if (genGv) {
                                    stateT = sand2State;
                                    stateB = sand2BState;
                                }
                                if (genSs) {
                                    stateT = sand1State;
                                    stateB = sand1BState;
                                }
                            }
                            if (y < msl && (stateT == null || stateT.getMaterial() == Material.AIR)) {
                                stateT = liquidState;
                            }
                            str = thick;
                            primer.setBlockState(x, y, z, y >= msl - 1 ? stateT : stateB);
                            continue;
                        }
                        if (str <= 0) continue;
                        --str;
                        primer.setBlockState(x, y, z, stateB);
                        continue;
                    }
                    str = -1;
                }
            }
        }
    }
}
