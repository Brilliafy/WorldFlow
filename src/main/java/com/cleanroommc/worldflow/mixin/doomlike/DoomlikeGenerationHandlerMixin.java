package com.cleanroommc.worldflow.mixin.doomlike;

import jaredbgreat.dldungeons.ConfigHandler;
import jaredbgreat.dldungeons.GenerationHandler;
import jaredbgreat.dldungeons.builder.Builder;
import jaredbgreat.dldungeons.themes.Sizes;
import jaredbgreat.dldungeons.util.cache.Coords;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.common.BiomeDictionary;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

/**
 * Eliminates DoomlikeDungeons' static shared {@code mrand} race inside {@code isDungeonCenter}
 * and eliminates ~169x per-chunk {@code new Random(...)}, {@code getSpawnPoint()}, and
 * {@code dimensions.contains(...)} overhead inside {@code findDungeonsToBuild()} using exact
 * inline 48-bit {@link Random} LCG arithmetic.
 */
@Mixin(value = GenerationHandler.class, remap = false)
public abstract class DoomlikeGenerationHandlerMixin {

    @Shadow
    private static int factor;

    @Shadow
    private static int minXZ;

    @Shadow
    private static HashSet<Integer> dimensions;

    @Unique
    private static volatile java.lang.reflect.Field worldflow$positiveDimsField;

    @Unique
    private static boolean worldflow$getPositiveDims() {
        try {
            java.lang.reflect.Field f = worldflow$positiveDimsField;
            if (f == null) {
                f = ConfigHandler.class.getDeclaredField("positiveDims");
                f.setAccessible(true);
                worldflow$positiveDimsField = f;
            }
            return f.getBoolean(null);
        } catch (Throwable ignored) {
            return true;
        }
    }

    @Unique
    private static boolean worldflow$isPrngCandidate(long seed, int dim, int chunkX, int chunkZ, int fac) {
        long r = ((seed + (long) dim + 2027L * (long) (chunkX / fac) + 1987L * (long) (chunkZ / fac)) ^ 0x5DEECE66DL) & ((1L << 48) - 1L);
        r = (r * 0x5DEECE66DL + 0xBL) & ((1L << 48) - 1L);
        int xrand = (int) (r >>> 16);
        if ((chunkX + xrand) % fac != 0) {
            return false;
        }
        r = (r * 0x5DEECE66DL + 0xBL) & ((1L << 48) - 1L);
        int zrand = (int) (r >>> 16);
        return (chunkZ + zrand) % fac == 0;
    }

    @Unique
    private static boolean worldflow$isBlockedBiome(World world, BlockPos.MutableBlockPos mpos, int chunkX, int chunkZ) {
        mpos.setPos(chunkX << 4, 63, chunkZ << 4);
        Set<BiomeDictionary.Type> types = BiomeDictionary.getTypes(world.getBiome(mpos));
        for (BiomeDictionary.Type type : types) {
            if (ConfigHandler.biomeExclusions.contains(type)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @author WorldFlow
     * @reason Replace shared static mrand field with allocation-free exact 48-bit LCG math.
     */
    @Overwrite(remap = false)
    private boolean isDungeonCenter(World world, long seed, int chunkX, int chunkZ, int dim) {
        if (dimensions.contains(world.provider.getDimension()) != worldflow$getPositiveDims()) {
            return false;
        }
        BlockPos spawn = world.getSpawnPoint();
        if (Math.abs(chunkX - spawn.getX() / 16) < minXZ || Math.abs(chunkZ - spawn.getZ() / 16) < minXZ) {
            return false;
        }
        int fac = factor;
        if (!worldflow$isPrngCandidate(seed, dim, chunkX, chunkZ, fac)) {
            return false;
        }
        return !worldflow$isBlockedBiome(world, new BlockPos.MutableBlockPos(), chunkX, chunkZ);
    }

    /**
     * @author WorldFlow
     * @reason Hoist dimension/spawn checks outside the ~169-chunk neighbor scan, inline exact LCG
     *         arithmetic (zero Random allocs), and skip empty ArrayList/Builder calls.
     */
    @Overwrite(remap = false)
    private void findDungeonsToBuild(World world, int chunkX, int chunkZ) {
        int dim = world.provider.getDimension();
        if (dimensions.contains(dim) != worldflow$getPositiveDims()) {
            return;
        }
        long seed = world.getSeed();
        BlockPos spawn = world.getSpawnPoint();
        int spawnCx = spawn.getX() / 16;
        int spawnCz = spawn.getZ() / 16;
        int min = minXZ;
        int fac = factor;
        int radius = Sizes.HUGE.chunkRadius;
        int sx = chunkX - radius;
        int ex = chunkX + radius;
        int sz = chunkZ - radius;
        int ez = chunkZ + radius;

        ArrayList<Coords> dungeonLocs = null;
        BlockPos.MutableBlockPos mpos = null;
        for (int i = sx; i <= ex; i++) {
            if (Math.abs(i - spawnCx) < min) {
                continue;
            }
            for (int j = sz; j <= ez; j++) {
                if (Math.abs(j - spawnCz) < min) {
                    continue;
                }
                if (!worldflow$isPrngCandidate(seed, dim, i, j, fac)) {
                    continue;
                }
                if (mpos == null) {
                    mpos = new BlockPos.MutableBlockPos();
                }
                if (worldflow$isBlockedBiome(world, mpos, i, j)) {
                    continue;
                }
                if (dungeonLocs == null) {
                    dungeonLocs = new ArrayList<>(4);
                }
                dungeonLocs.add(new Coords(i, j, dim));
            }
        }
        if (dungeonLocs == null) {
            return;
        }
        if (dungeonLocs.size() > 1) {
            dungeonLocs.sort(Coords.HashCompare.C);
        }
        try {
            Builder.buildDungeonsChunk(chunkX, chunkZ, dungeonLocs, world);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }
}
