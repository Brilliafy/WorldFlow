package com.cleanroommc.worldflow.mixin.arachnid;

import com.cleanroommc.worldflow.pipeline.compat.arachnid.ArachnidScratch;

import com.thesmiley7.arachnid.world.gen.CaveWebsFeature;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import java.util.Random;

/**
 * Eliminates per-Y/per-check BlockPos allocations and duplicate isAirBlock()+getBlockState() calls.
 */
@Mixin(value = CaveWebsFeature.class, remap = false)
public abstract class CaveWebsFeatureMixin {

    /**
     * @author WorldFlow
     * @reason Reuse MutableBlockPos and single getBlockState per probe.
     */
    @Overwrite
    public static boolean place(World level, Random r, int x, int z) {
        int surface = level.getHeight(x, z);
        int top = surface - 10;
        int airRun = 0;
        int placed = 0;
        BlockPos.MutableBlockPos m = ArachnidScratch.MUTABLE_POS.get();
        for (int y = 6; y < top && placed == 0; y++) {
            m.setPos(x, y, z);
            IBlockState s = level.getBlockState(m);
            Material mat = s.getMaterial();
            if (mat == Material.AIR) {
                airRun++;
                continue;
            }
            if (airRun >= 7 && s.isFullCube() && !mat.isLiquid()) {
                int uy = y - 1;
                if (wf$wide(level, x, uy, z)) {
                    placed = wf$spin(level, r, x, uy, z);
                }
            }
            airRun = 0;
        }
        return placed > 0;
    }

    private static boolean wf$wide(World level, int cx, int uy, int cz) {
        int air = 0;
        int y = uy - 1;
        BlockPos.MutableBlockPos m = ArachnidScratch.MUTABLE_POS_2.get();
        for (int dz = -3; dz <= 3; dz += 3) {
            for (int dx = -3; dx <= 3; dx += 3) {
                m.setPos(cx + dx, y, cz + dz);
                IBlockState s = level.getBlockState(m);
                if (s.getBlock().isAir(s, level, m) && !s.getMaterial().isLiquid()) {
                    air++;
                }
            }
        }
        return air >= 7;
    }

    private static int wf$spin(World level, Random r, int cx, int cy, int cz) {
        int n = 3 + r.nextInt(6);
        int done = 0;
        BlockPos.MutableBlockPos m = ArachnidScratch.MUTABLE_POS_2.get();
        IBlockState web = ArachnidScratch.WEB;
        for (int i = 0; i < n * 4 && done < n; i++) {
            int px = cx + r.nextInt(7) - 3;
            int pz = cz + r.nextInt(7) - 3;
            int py = cy + 3;
            m.setPos(px, py, pz);
            IBlockState s = level.getBlockState(m);
            for (int k = 0; k < 6 && !s.getBlock().isAir(s, level, m); k++) {
                py--;
                m.setPos(px, py, pz);
                s = level.getBlockState(m);
            }
            if (!s.getBlock().isAir(s, level, m)) continue;
            m.setPos(px, py + 1, pz);
            if (!level.getBlockState(m).isFullCube()) continue;
            int drop = r.nextInt(5) == 0 ? 1 + r.nextInt(2) : 0;
            for (int k = 0; k <= drop; k++) {
                m.setPos(px, py - k, pz);
                IBlockState cur = level.getBlockState(m);
                if (!cur.getBlock().isAir(cur, level, m) || cur.getMaterial().isLiquid()) break;
                level.setBlockState(m.toImmutable(), web, 2);
                done++;
            }
        }
        return done;
    }
}
