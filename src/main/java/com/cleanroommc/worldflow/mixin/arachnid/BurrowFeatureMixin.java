package com.cleanroommc.worldflow.mixin.arachnid;

import com.cleanroommc.worldflow.pipeline.compat.arachnid.ArachnidScratch;

import com.thesmiley7.arachnid.common.Species;
import com.thesmiley7.arachnid.entity.SpiderEntity;
import com.thesmiley7.arachnid.events.SpiderEvents;
import com.thesmiley7.arachnid.world.gen.BurrowFeature;
import net.minecraft.block.Block;
import net.minecraft.block.BlockLog;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.init.Blocks;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import java.util.Random;

/**
 * Eliminates ~2,200+ BlockPos allocations per burrow placement via ThreadLocal MutableBlockPos.
 */
@Mixin(value = BurrowFeature.class, remap = false)
public abstract class BurrowFeatureMixin {

    /**
     * @author WorldFlow
     * @reason Reuse MutableBlockPos across 3D log/liquid scans, carveDisc, touchesWall, and surface descents.
     */
    @Overwrite
    public static boolean place(World level, Random r, int x, int z) {
        BlockPos.MutableBlockPos m = ArachnidScratch.MUTABLE_POS.get();
        int topY = wf$surfaceY(level, x, z, m);
        m.setPos(x, topY - 1, z);
        if (!wf$ground(level.getBlockState(m))) return false;
        m.setPos(x, topY, z);
        if (!level.getBlockState(m).getMaterial().isReplaceable()) return false;

        for (int k = 0; k < 8; k++) {
            double a = (double) k * Math.PI / 4.0;
            int hx = x + (int) Math.round(Math.cos(a) * 4.0);
            int hz = z + (int) Math.round(Math.sin(a) * 4.0);
            int hy = wf$surfaceY(level, hx, hz, m);
            if (Math.abs(hy - topY) > 2) return false;
            m.setPos(hx, hy - 1, hz);
            if (level.getBlockState(m).getMaterial().isLiquid()) return false;
        }
        for (int dy = -1; dy <= 8; dy++) {
            for (int dz = -4; dz <= 4; dz++) {
                for (int dx = -4; dx <= 4; dx++) {
                    m.setPos(x + dx, topY + dy, z + dz);
                    if (level.getBlockState(m).getBlock() instanceof BlockLog) {
                        return false;
                    }
                }
            }
        }
        int depth = 10 + r.nextInt(5);
        int floor = topY - depth;
        if (floor < 8) return false;

        double ph = r.nextDouble() * 6.28;
        double rad = 2.3;
        for (int y = topY; y >= floor - 1; y--) {
            for (int dz = -4; dz <= 4; dz++) {
                for (int dx = -4; dx <= 4; dx++) {
                    m.setPos(x + dx, y, z + dz);
                    if (level.getBlockState(m).getMaterial().isLiquid()) {
                        return false;
                    }
                }
            }
        }

        double cx = (double) x + 0.5;
        double cz = (double) z + 0.5;
        for (int y = topY + 3; y >= floor + 3; y--) {
            double t = (double) (topY - y) / (double) depth;
            double ox = cx + 0.6 * Math.sin(ph + t * 3.1);
            double oz = cz + 0.6 * Math.cos(ph * 0.7 + t * 2.4);
            double rr = rad + 0.3 * Math.sin(ph + (double) y * 0.9);
            wf$carveDisc(level, ox, y, oz, rr, m);
        }
        double bx = cx + 0.6 * Math.sin(ph + 3.1);
        double bz = cz + 0.6 * Math.cos(ph * 0.7 + 2.4);
        for (int dy = 0; dy <= 3; dy++) {
            double frac = (double) dy / 4.2;
            wf$carveDisc(level, bx, floor + dy, bz, 3.6 * Math.sqrt(1.0 - frac * frac), m);
        }

        int homeX = (int) Math.floor(bx);
        int homeZ = (int) Math.floor(bz);
        BlockPos home = new BlockPos(homeX, floor, homeZ);
        for (int dz = -4; dz <= 4; dz++) {
            for (int dx = -4; dx <= 4; dx++) {
                if (dx * dx + dz * dz > 13) continue;
                m.setPos(homeX + dx, floor - 1, homeZ + dz);
                if (!level.getBlockState(m).isFullCube()) {
                    level.setBlockState(m.toImmutable(), ArachnidScratch.COARSE_DIRT, 2);
                }
            }
        }
        for (int i = 0; i < 14; i++) {
            int wx = homeX + r.nextInt(9) - 4;
            int wz = homeZ + r.nextInt(9) - 4;
            int wy = floor + r.nextInt(4);
            m.setPos(wx, wy, wz);
            IBlockState s = level.getBlockState(m);
            if (s.getBlock().isAir(s, level, m) && wf$touchesWall(level, wx, wy, wz)) {
                level.setBlockState(m.toImmutable(), ArachnidScratch.WEB, 2);
            }
        }
        for (int i = 0; i < 4; i++) {
            int dx = r.nextInt(5) - 2;
            int dz = r.nextInt(5) - 2;
            if (dx == 0 && dz == 0) continue;
            m.setPos(homeX + dx, floor, homeZ + dz);
            IBlockState s = level.getBlockState(m);
            if (s.getBlock().isAir(s, level, m)) {
                level.setBlockState(m.toImmutable(), r.nextInt(3) == 0 ? ArachnidScratch.RED_MUSHROOM : ArachnidScratch.BONE_BLOCK, 2);
            }
        }
        for (int y = floor + 4; y < topY - 1; y++) {
            if (r.nextInt(4) != 0) continue;
            double a = r.nextDouble() * 6.28;
            int wx = (int) Math.floor(cx + Math.cos(a) * 2.2);
            int wz = (int) Math.floor(cz + Math.sin(a) * 2.2);
            m.setPos(wx, y, wz);
            IBlockState s = level.getBlockState(m);
            if (s.getBlock().isAir(s, level, m) && wf$touchesWall(level, wx, y, wz)) {
                level.setBlockState(m.toImmutable(), ArachnidScratch.WEB, 2);
            }
        }
        for (int dz = -4; dz <= 4; dz++) {
            for (int dx = -4; dx <= 4; dx++) {
                int dSq = dx * dx + dz * dz;
                if (dSq < 6 || dSq > 15) continue; // 2.6^2=6.76, 3.9^2=15.21
                double d = Math.sqrt(dSq);
                if (d < 2.6 || d > 3.9 || r.nextInt(3) == 0) continue;
                int sx = x + dx;
                int sz = z + dz;
                int sy = wf$surfaceY(level, sx, sz, m) - 1;
                m.setPos(sx, sy, sz);
                if (wf$ground(level.getBlockState(m))) {
                    level.setBlockState(m.toImmutable(), r.nextBoolean() ? ArachnidScratch.COARSE_DIRT : ArachnidScratch.DIRT, 2);
                }
            }
        }

        double roll = r.nextDouble();
        Species sp = roll < 0.45 ? Species.WOLF : (roll < 0.75 ? Species.BIRDEATER : Species.GIANT);
        Entity e = EntityList.newEntity(SpiderEvents.type(sp), level);
        if (e instanceof SpiderEntity) {
            SpiderEntity se = (SpiderEntity) e;
            se.setLocationAndAngles((double) homeX + 0.5, floor, (double) homeZ + 0.5, r.nextFloat() * 360.0f, 0.0f);
            se.onInitialSpawn(level.getDifficultyForLocation(home), null);
            se.setBurrowHome(home);
            level.spawnEntity(se);
        }
        return true;
    }

    private static int wf$surfaceY(World level, int x, int z, BlockPos.MutableBlockPos m) {
        int y = level.getHeight(x, z);
        while (y > 1) {
            m.setPos(x, y - 1, z);
            IBlockState b = level.getBlockState(m);
            Material mat = b.getMaterial();
            Block blk = b.getBlock();
            if (mat != Material.AIR && !mat.isReplaceable() && blk != Blocks.SNOW && blk != Blocks.SNOW_LAYER) {
                break;
            }
            y--;
        }
        return y;
    }

    private static void wf$carveDisc(World level, double x, int y, double z, double rr, BlockPos.MutableBlockPos m) {
        int ri = (int) Math.ceil(rr);
        double rrSq = rr * rr;
        int fx = (int) Math.floor(x);
        int fz = (int) Math.floor(z);
        IBlockState air = ArachnidScratch.AIR;
        for (int dz = -ri; dz <= ri; dz++) {
            int Z = fz + dz;
            double ez = (double) Z + 0.5 - z;
            double ezSq = ez * ez;
            for (int dx = -ri; dx <= ri; dx++) {
                int X = fx + dx;
                double ex = (double) X + 0.5 - x;
                if (ex * ex + ezSq > rrSq) continue;
                m.setPos(X, y, Z);
                IBlockState s = level.getBlockState(m);
                if (s.getBlock() == Blocks.BEDROCK || s.getMaterial() == Material.AIR) continue;
                level.setBlockState(m.toImmutable(), air, 2);
            }
        }
    }

    private static boolean wf$touchesWall(World level, int x, int y, int z) {
        int n = 0;
        BlockPos.MutableBlockPos m = ArachnidScratch.MUTABLE_POS_2.get();
        EnumFacing[] facings = ArachnidScratch.FACINGS;
        for (int i = 0; i < facings.length; i++) {
            EnumFacing d = facings[i];
            m.setPos(x + d.getXOffset(), y + d.getYOffset(), z + d.getZOffset());
            if (level.getBlockState(m).isFullCube()) {
                if (++n >= 2) return true;
            }
        }
        return false;
    }

    private static boolean wf$ground(IBlockState s) {
        Block b = s.getBlock();
        if (b == Blocks.DIRT || b == Blocks.GRASS || b == Blocks.SAND || b == Blocks.GRAVEL
                || b == Blocks.STONE || b == Blocks.HARDENED_CLAY || b == Blocks.SNOW) {
            return true;
        }
        Material mat = s.getMaterial();
        return mat == Material.GROUND || mat == Material.GRASS || mat == Material.SAND
                || mat == Material.ROCK || mat == Material.CLAY;
    }
}
