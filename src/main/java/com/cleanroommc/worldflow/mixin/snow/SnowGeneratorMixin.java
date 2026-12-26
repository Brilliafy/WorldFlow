package com.cleanroommc.worldflow.mixin.snow;

import com.cleanroommc.worldflow.debug.DtForensics;
import com.cleanroommc.worldflow.pipeline.ProtoChunk;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.Block;
import net.minecraft.block.BlockFalling;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.IChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import snownee.snow.ModConfig;
import snownee.snow.ModSnowBlock;
import snownee.snow.SnowGenerator;

import java.util.Random;

/**
 * Snow! Real Magic!'s {@code SnowGenerator} scans 256 columns per chunk allocating
 * {@code BlockPos} and querying {@code getPrecipitationHeight} + {@code getBiome} +
 * {@code canBlockFreezeWater} in every dimension — even Nether, End, and warm sky-lit chunks.
 * On cold/mixed chunks, uses a RYOW-safe 2x2 {@link ExtendedBlockStorage} cache, a single
 * {@link BlockPos.MutableBlockPos}, skips {@code canBlockFreezeWater} on non-water blocks,
 * checks biome temperature before {@code getLightFor}, and wraps {@code fallInstantly} in
 * {@code try/finally}.
 */
@Mixin(value = SnowGenerator.class, remap = false)
public abstract class SnowGeneratorMixin {

    @Unique
    private static final float WORLDFLOW_FREEZE_TEMP = 0.15f;
    @Unique
    private static final float WORLDFLOW_TEMP_DROP_PER_Y = 0.05f / 30.0f;
    @Unique
    private static final float WORLDFLOW_NOISE_MARGIN = 6.0f;

    /**
     * @author WorldFlow
     * @reason Skip non-skylight/all-warm chunks; optimize cold/mixed chunks with 2x2 chunk cache and MutableBlockPos.
     */
    @Overwrite
    public void generate(Random random, int chunkX, int chunkZ, World world,
                         IChunkGenerator chunkGenerator, IChunkProvider chunkProvider) {
        if (!ModConfig.placeSnowInBlock || !ModConfig.replaceSnowWorldGen) {
            return;
        }
        if (world == null || world.provider == null || !world.provider.hasSkyLight()) {
            DtForensics.SNOW_SKIP_NON_SKY.incrementAndGet();
            return;
        }
        boolean generating = ThreadLocalWorldView.isGenerating();
        Chunk c00 = worldflow$lookupChunkNoGen(world, chunkProvider, generating, chunkX, chunkZ);
        Chunk c10 = worldflow$lookupChunkNoGen(world, chunkProvider, generating, chunkX + 1, chunkZ);
        Chunk c01 = worldflow$lookupChunkNoGen(world, chunkProvider, generating, chunkX, chunkZ + 1);
        Chunk c11 = worldflow$lookupChunkNoGen(world, chunkProvider, generating, chunkX + 1, chunkZ + 1);
        if (c00 != null && c10 != null && c01 != null && c11 != null
                && worldflow$allChunksTooWarm(c00, c10, c01, c11)) {
            DtForensics.SNOW_SKIP_WARM.incrementAndGet();
            return;
        }

        long t0 = System.nanoTime();
        boolean pre = BlockFalling.fallInstantly;
        BlockFalling.fallInstantly = true;
        try {
            int baseX = (chunkX << 4) + 8;
            int baseZ = (chunkZ << 4) + 8;
            ExtendedBlockStorage[] e00 = c00 != null ? c00.getBlockStorageArray() : null;
            ExtendedBlockStorage[] e10 = c10 != null ? c10.getBlockStorageArray() : null;
            ExtendedBlockStorage[] e01 = c01 != null ? c01.getBlockStorageArray() : null;
            ExtendedBlockStorage[] e11 = c11 != null ? c11.getBlockStorageArray() : null;
            ThreadLocalWorldView.GenerationWorkerContext ctx = ThreadLocalWorldView.getContext();
            boolean s00 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunkX, chunkZ));
            boolean s10 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunkX + 1, chunkZ));
            boolean s01 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunkX, chunkZ + 1));
            boolean s11 = ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunkX + 1, chunkZ + 1));

            BiomeProvider bp = world.getBiomeProvider();
            BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
            BlockPos.MutableBlockPos mpos2 = new BlockPos.MutableBlockPos();
            IBlockState iceState = Blocks.ICE.getDefaultState();

            for (int k2 = 0; k2 < 16; k2++) {
                int wx = baseX + k2;
                int cdx = (wx >> 4) - chunkX;
                for (int j3 = 0; j3 < 16; j3++) {
                    int wz = baseZ + j3;
                    int cdz = (wz >> 4) - chunkZ;
                    Chunk ch;
                    ExtendedBlockStorage[] secs;
                    boolean hasStaged;
                    if ((cdx | cdz) == 0) {
                        ch = c00; secs = e00; hasStaged = s00;
                    } else if (cdx == 1 && cdz == 0) {
                        ch = c10; secs = e10; hasStaged = s10;
                    } else if (cdx == 0 && cdz == 1) {
                        ch = c01; secs = e01; hasStaged = s01;
                    } else {
                        ch = c11; secs = e11; hasStaged = s11;
                    }

                    mpos.setPos(wx, 0, wz);
                    BlockPos topPos = ch != null ? ch.getPrecipitationHeight(mpos) : world.getPrecipitationHeight(mpos);
                    int y1 = topPos.getY();
                    int y2 = y1 - 1;
                    mpos2.setPos(wx, y2, wz);

                    IBlockState belowState = worldflow$getState(world, secs, hasStaged, wx, y2, wz, mpos2);
                    Block belowBlock = belowState.getBlock();
                    if ((belowBlock == Blocks.WATER || belowBlock == Blocks.FLOWING_WATER)
                            && world.canBlockFreezeWater(mpos2)) {
                        world.setBlockState(mpos2.toImmutable(), iceState, 2);
                        if (ctx != null) {
                            long key = ChunkPos.asLong(wx >> 4, wz >> 4);
                            if (cdx == 0 && cdz == 0) s00 = ctx.hasStagedOverlayForChunk(key);
                            else if (cdx == 1 && cdz == 0) s10 = ctx.hasStagedOverlayForChunk(key);
                            else if (cdx == 0 && cdz == 1) s01 = ctx.hasStagedOverlayForChunk(key);
                            else s11 = ctx.hasStagedOverlayForChunk(key);
                            hasStaged = (cdx == 0 && cdz == 0) ? s00 : (cdx == 1 && cdz == 0) ? s10 : (cdx == 0 && cdz == 1) ? s01 : s11;
                        }
                        belowState = iceState;
                    }

                    int targetY = ModSnowBlock.canContainState(belowState) ? y2 : y1;
                    mpos.setPos(wx, targetY, wz);
                    Biome biome = ch != null ? ch.getBiome(mpos, bp) : world.getBiome(mpos);
                    if (biome.getTemperature(mpos) >= WORLDFLOW_FREEZE_TEMP) {
                        continue;
                    }
                    IBlockState curState = (targetY == y2) ? belowState
                            : worldflow$getState(world, secs, hasStaged, wx, targetY, wz, mpos);
                    Block curBlock = curState.getBlock();
                    if (curBlock == Blocks.SNOW_LAYER) {
                        continue;
                    }
                    if (curBlock != Blocks.AIR && !ModSnowBlock.canContainState(curState)) {
                        continue;
                    }
                    if (targetY >= 0 && world.getLightFor(EnumSkyBlock.BLOCK, mpos) < 10) {
                        ModSnowBlock.placeLayersOn(world, mpos.toImmutable(), 1, false, false, 2);
                        if (ctx != null) {
                            long key = ChunkPos.asLong(wx >> 4, wz >> 4);
                            if (cdx == 0 && cdz == 0) s00 = ctx.hasStagedOverlayForChunk(key);
                            else if (cdx == 1 && cdz == 0) s10 = ctx.hasStagedOverlayForChunk(key);
                            else if (cdx == 0 && cdz == 1) s01 = ctx.hasStagedOverlayForChunk(key);
                            else s11 = ctx.hasStagedOverlayForChunk(key);
                        }
                    }
                }
            }
        } finally {
            BlockFalling.fallInstantly = pre;
            DtForensics.SNOW_RAN_FULL.incrementAndGet();
            DtForensics.SNOW_RAN_NANOS.addAndGet(System.nanoTime() - t0);
        }
    }

    @Unique
    private static IBlockState worldflow$getState(World world, ExtendedBlockStorage[] secs,
                                                  boolean hasStaged, int x, int y, int z,
                                                  BlockPos.MutableBlockPos mpos) {
        if (y < 0 || y >= 256) {
            return Blocks.AIR.getDefaultState();
        }
        if (secs != null && !hasStaged) {
            ExtendedBlockStorage sec = secs[y >> 4];
            return (sec != null && sec != Chunk.NULL_BLOCK_STORAGE)
                    ? sec.get(x & 15, y & 15, z & 15) : Blocks.AIR.getDefaultState();
        }
        mpos.setPos(x, y, z);
        return world.getBlockState(mpos);
    }

    @Unique
    private static boolean worldflow$allChunksTooWarm(Chunk c00, Chunk c10, Chunk c01, Chunk c11) {
        int maxY = Math.max(
                Math.max(c00.getTopFilledSegment(), c10.getTopFilledSegment()),
                Math.max(c01.getTopFilledSegment(), c11.getTopFilledSegment())) + 16;
        if (maxY > 255) {
            maxY = 255;
        }
        float maxDrop = maxY > 64 ? (WORLDFLOW_NOISE_MARGIN + (maxY - 64)) * WORLDFLOW_TEMP_DROP_PER_Y : 0.0f;

        long s0 = 0L, s1 = 0L, s2 = 0L, s3 = 0L;
        int lastId = -1;
        Chunk[] chunks = new Chunk[]{c00, c10, c01, c11};
        for (int ci = 0; ci < 4; ci++) {
            byte[] biomes = chunks[ci].getBiomeArray();
            if (biomes == null || biomes.length < 256) {
                return false;
            }
            for (int i = 0; i < 256; i++) {
                int id = biomes[i] & 0xFF;
                if (id == lastId) {
                    continue;
                }
                lastId = id;
                int word = id >>> 6;
                long bit = 1L << (id & 63);
                if ((word == 0 && (s0 & bit) != 0L)
                        || (word == 1 && (s1 & bit) != 0L)
                        || (word == 2 && (s2 & bit) != 0L)
                        || (word == 3 && (s3 & bit) != 0L)) {
                    continue;
                }
                Biome biome = Biome.getBiomeForId(id);
                if (biome == null || biome.getEnableSnow() || biome.getDefaultTemperature() - maxDrop < WORLDFLOW_FREEZE_TEMP) {
                    return false;
                }
                if (word == 0) s0 |= bit;
                else if (word == 1) s1 |= bit;
                else if (word == 2) s2 |= bit;
                else s3 |= bit;
            }
        }
        return true;
    }

    @Unique
    private static Chunk worldflow$lookupChunkNoGen(World world, IChunkProvider chunkProvider,
                                                    boolean generating, int cx, int cz) {
        if (generating) {
            ProtoChunk proto = ThreadLocalWorldView.getLocalProtoChunk(world, cx, cz);
            return proto != null ? proto.getChunk() : null;
        }
        return chunkProvider != null ? chunkProvider.getLoadedChunk(cx, cz) : null;
    }
}
