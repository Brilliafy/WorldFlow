package com.cleanroommc.worldflow.mixin.coralreef;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.NoiseGeneratorOctaves;
import net.minecraft.world.gen.feature.WorldGenerator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import primetoxinz.coralreef.CoralReef;
import primetoxinz.coralreef.GeneratorReef;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * Fixes CoralReef's shared mutable {@code double[] noise} race across worker threads, caches
 * configured biome whitelist names in a {@link Set}, skips vertical {@code getTop} scans in
 * disallowed biomes (while keeping RNG consumption identical), and reads heightmap/storage
 * directly through a RYOW-safe 2x2 chunk cache with zero per-column {@code BlockPos} churn.
 */
@Mixin(value = GeneratorReef.class, remap = false)
public abstract class CoralReefGeneratorMixin {

    @Shadow @Final protected static NoiseGeneratorOctaves CORAL_REEF_NOISE;
    @Shadow private WorldGenerator genReef;
    @Shadow private WorldGenerator genReefRock;

    @Unique
    private static final ThreadLocal<double[]> WORLDFLOW_NOISE = ThreadLocal.withInitial(() -> new double[256]);

    @Unique
    private static volatile String[] worldflow$cachedBiomeArr;
    @Unique
    private static volatile Set<String> worldflow$cachedBiomeSet = Collections.emptySet();

    @Unique
    private static Set<String> worldflow$getBiomeSet() {
        String[] cfg = CoralReef.ConfigHandler.biomes;
        if (cfg == null || cfg.length == 0) {
            return Collections.emptySet();
        }
        if (cfg != worldflow$cachedBiomeArr) {
            HashSet<String> set = new HashSet<>(cfg.length * 2);
            for (String s : cfg) {
                if (s != null) {
                    set.add(s.toLowerCase(Locale.ROOT));
                }
            }
            worldflow$cachedBiomeSet = set;
            worldflow$cachedBiomeArr = cfg;
        }
        return worldflow$cachedBiomeSet;
    }

    @Unique
    private static boolean worldflow$reefFromNoise(double[] noise, int x, int y, int z, Random rand) {
        double d = noise[(x << 4) + z] * 0.5;
        double ybelow = y < 64 ? (64 - y) : 0;
        d *= 1.81E-4 * ybelow * ybelow - 0.1705 * ybelow + 4.0;
        d -= rand.nextDouble() * 0.1;
        return Math.pow(d, 5.0) > 0.005;
    }

    @Unique
    private static int worldflow$getTopYFast(World world, Chunk chunk, ExtendedBlockStorage[] secs,
                                             boolean hasStaged, int wx, int wz, BlockPos.MutableBlockPos mpos) {
        int lx = wx & 15;
        int lz = wz & 15;
        int y = chunk != null ? chunk.getHeightValue(lx, lz) : world.getHeight(wx, wz);
        if (y > 255) {
            y = 255;
        }
        while (y >= 0) {
            IBlockState state;
            if (secs != null && !hasStaged) {
                ExtendedBlockStorage sec = secs[y >> 4];
                state = (sec != null && sec != Chunk.NULL_BLOCK_STORAGE)
                        ? sec.get(lx, y & 15, lz) : Blocks.AIR.getDefaultState();
            } else {
                mpos.setPos(wx, y, wz);
                state = world.getBlockState(mpos);
            }
            Material mat = state.getMaterial();
            if (mat.blocksMovement() && mat != Material.PLANTS && mat != Material.LEAVES) {
                mpos.setPos(wx, y, wz);
                if (!state.getBlock().isFoliage(world, mpos)) {
                    return y;
                }
            }
            y--;
        }
        return -1;
    }

    /**
     * @author WorldFlow
     * @reason Use thread-local noise buffer, biome Set pre-check (RNG-identical), and direct chunk top scan.
     */
    @Overwrite
    private void reef(World world, Random rand, int chunkX, int chunkZ) {
        double[] noise = WORLDFLOW_NOISE.get();
        CORAL_REEF_NOISE.generateNoiseOctaves(noise, chunkX << 4, 0, chunkZ << 4, 16, 1, 16, 0.03125, 1.0, 0.03125);
        Set<String> allowedBiomes = worldflow$getBiomeSet();
        boolean checkBiomes = !allowedBiomes.isEmpty();

        int baseX = (chunkX << 4) + 8;
        int baseZ = (chunkZ << 4) + 8;
        IChunkProvider cp = world.getChunkProvider();
        Chunk ch00 = cp.getLoadedChunk(chunkX, chunkZ);
        Chunk ch10 = cp.getLoadedChunk(chunkX + 1, chunkZ);
        Chunk ch01 = cp.getLoadedChunk(chunkX, chunkZ + 1);
        Chunk ch11 = cp.getLoadedChunk(chunkX + 1, chunkZ + 1);
        ExtendedBlockStorage[] e00 = ch00 != null ? ch00.getBlockStorageArray() : null;
        ExtendedBlockStorage[] e10 = ch10 != null ? ch10.getBlockStorageArray() : null;
        ExtendedBlockStorage[] e01 = ch01 != null ? ch01.getBlockStorageArray() : null;
        ExtendedBlockStorage[] e11 = ch11 != null ? ch11.getBlockStorageArray() : null;
        ThreadLocalWorldView.GenerationWorkerContext ctx = ThreadLocalWorldView.getContext();
        boolean s00 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunkX, chunkZ));
        boolean s10 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunkX + 1, chunkZ));
        boolean s01 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunkX, chunkZ + 1));
        boolean s11 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunkX + 1, chunkZ + 1));

        BiomeProvider bp = checkBiomes ? world.getBiomeProvider() : null;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        Biome lastBiome = null;
        boolean lastBiomeOk = false;

        for (int x = 0; x < 16; x++) {
            int wx = baseX + x;
            int cdx = (wx >> 4) - chunkX;
            for (int z = 0; z < 16; z++) {
                int wz = baseZ + z;
                int cdz = (wz >> 4) - chunkZ;
                Chunk ch;
                ExtendedBlockStorage[] secs;
                boolean hasStaged;
                if ((cdx | cdz) == 0) {
                    ch = ch00; secs = e00; hasStaged = s00;
                } else if (cdx == 1 && cdz == 0) {
                    ch = ch10; secs = e10; hasStaged = s10;
                } else if (cdx == 0 && cdz == 1) {
                    ch = ch01; secs = e01; hasStaged = s01;
                } else {
                    ch = ch11; secs = e11; hasStaged = s11;
                }

                if (checkBiomes) {
                    mpos.setPos(wx, 0, wz);
                    Biome biome = ch != null ? ch.getBiome(mpos, bp) : world.getBiome(mpos);
                    if (biome != lastBiome) {
                        lastBiome = biome;
                        ResourceLocation rl = biome.getRegistryName();
                        lastBiomeOk = rl != null && allowedBiomes.contains(rl.getPath().toLowerCase(Locale.ROOT));
                    }
                    if (!lastBiomeOk) {
                        // Preserve exact RNG stream (orig calls reefFromNoise before checking biome).
                        rand.nextDouble();
                        continue;
                    }
                }

                int topY = worldflow$getTopYFast(world, ch, secs, hasStaged, wx, wz, mpos);
                if (!worldflow$reefFromNoise(noise, x, topY, z, rand)) {
                    continue;
                }
                this.genReef.generate(world, rand, new BlockPos(wx, topY, wz));
                if (ctx != null) {
                    long key = ChunkPos.asLong(wx >> 4, wz >> 4);
                    if (cdx == 0 && cdz == 0) {
                        s00 = ctx.hasStagedOverlayForChunk(key);
                    } else if (cdx == 1 && cdz == 0) {
                        s10 = ctx.hasStagedOverlayForChunk(key);
                    } else if (cdx == 0 && cdz == 1) {
                        s01 = ctx.hasStagedOverlayForChunk(key);
                    } else {
                        s11 = ctx.hasStagedOverlayForChunk(key);
                    }
                }
            }
        }
    }

    /**
     * @author WorldFlow
     * @reason Avoid duplicate BlockPos(x, 0, z) allocations during rock placement top scan.
     */
    @Overwrite
    private void rock(World world, Random rand, int chunkX, int chunkZ) {
        int x = (chunkX << 4) + 8 + rand.nextInt(16);
        int z = (chunkZ << 4) + 8 + rand.nextInt(16);
        int ccx = x >> 4;
        int ccz = z >> 4;
        Chunk ch = world.getChunkProvider().getLoadedChunk(ccx, ccz);
        ThreadLocalWorldView.GenerationWorkerContext ctx = ThreadLocalWorldView.getContext();
        boolean hasStaged = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(ccx, ccz));
        int topY = worldflow$getTopYFast(world, ch, ch != null ? ch.getBlockStorageArray() : null,
                hasStaged, x, z, new BlockPos.MutableBlockPos());
        this.genReefRock.generate(world, rand, new BlockPos(x, topY + 1, z));
    }
}
