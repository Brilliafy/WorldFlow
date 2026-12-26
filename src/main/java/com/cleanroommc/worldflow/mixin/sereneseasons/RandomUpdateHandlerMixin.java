package com.cleanroommc.worldflow.mixin.sereneseasons;

import com.cleanroommc.worldflow.mixin.BlockIceInvoker;
import com.cleanroommc.worldflow.mixin.WorldLcgAccessor;
import net.minecraft.block.Block;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import sereneseasons.api.season.Season;
import sereneseasons.api.season.SeasonHelper;
import sereneseasons.config.BiomeConfig;
import sereneseasons.config.SeasonsConfig;
import sereneseasons.handler.season.RandomUpdateHandler;
import sereneseasons.init.ModConfig;
import sereneseasons.season.SeasonASMHelper;

import java.util.Iterator;

/**
 * Eliminates per-chunk BlockPos allocations and redundant subSeason switch in
 * SereneSeasons RandomUpdateHandler.onWorldTick.
 */
@Mixin(value = RandomUpdateHandler.class, remap = false)
public abstract class RandomUpdateHandlerMixin {

    private static final ThreadLocal<BlockPos.MutableBlockPos> MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    /**
     * @author WorldFlow
     * @reason Hoist season melt chance outside chunk loop and reuse MutableBlockPos.
     */
    @Overwrite
    public void onWorldTick(TickEvent.WorldTickEvent event) {
        if (event.phase != TickEvent.Phase.END || event.side != Side.SERVER) {
            return;
        }
        Season.SubSeason subSeason = SeasonHelper.getSeasonState(event.world).getSubSeason();
        Season season = subSeason.getSeason();
        if (season == Season.WINTER) {
            if (!ModConfig.seasons.changeWeatherFrequency) {
                return;
            }
            if (event.world.getWorldInfo().isThundering()) {
                event.world.getWorldInfo().setThundering(false);
            }
            if (!event.world.getWorldInfo().isRaining() && event.world.getWorldInfo().getRainTime() > 36000) {
                event.world.getWorldInfo().setRainTime(event.world.rand.nextInt(24000) + 12000);
            }
            return;
        }
        if (ModConfig.seasons.changeWeatherFrequency) {
            if (season == Season.SPRING) {
                if (!event.world.getWorldInfo().isRaining() && event.world.getWorldInfo().getRainTime() > 96000) {
                    event.world.getWorldInfo().setRainTime(event.world.rand.nextInt(84000) + 12000);
                }
            } else if (season == Season.SUMMER && !event.world.getWorldInfo().isThundering() && event.world.getWorldInfo().getThunderTime() > 36000) {
                event.world.getWorldInfo().setThunderTime(event.world.rand.nextInt(24000) + 12000);
            }
        }
        if (!ModConfig.seasons.generateSnowAndIce || !SeasonsConfig.isDimensionWhitelisted(event.world.provider.getDimension())) {
            return;
        }

        final int meltChance;
        switch (subSeason) {
            case EARLY_SPRING:
                meltChance = 16;
                break;
            case MID_SPRING:
                meltChance = 12;
                break;
            case LATE_SPRING:
                meltChance = 8;
                break;
            default:
                meltChance = 4;
                break;
        }

        WorldServer world = (WorldServer) event.world;
        WorldLcgAccessor lcgAccess = (WorldLcgAccessor) world;
        Iterator<Chunk> iterator = world.getPersistentChunkIterable(world.getPlayerChunkMap().getChunkIterator());
        BlockPos.MutableBlockPos mpos = MUTABLE_POS.get();
        while (iterator.hasNext()) {
            Chunk chunk = iterator.next();
            if (world.rand.nextInt(meltChance) != 0) {
                continue;
            }
            int nextLcg = lcgAccess.wf$getUpdateLCG() * 3 + 1013904223;
            lcgAccess.wf$setUpdateLCG(nextLcg);
            int randOffset = nextLcg >> 2;
            int wx = (chunk.x << 4) + (randOffset & 0xF);
            int wz = (chunk.z << 4) + (randOffset >> 8 & 0xF);
            mpos.setPos(wx, 0, wz);
            BlockPos precip = world.getPrecipitationHeight(mpos);
            Biome biome = world.getBiome(precip);
            if (!BiomeConfig.enablesSeasonalEffects(biome)) {
                continue;
            }
            boolean first = true;
            for (int y = precip.getY(); y >= 0; y--) {
                Block block = chunk.getBlockState(wx, y, wz).getBlock();
                if (block == Blocks.SNOW_LAYER) {
                    mpos.setPos(wx, y, wz);
                    if (SeasonASMHelper.getFloatTemperature(world, biome, mpos) >= 0.15f) {
                        world.setBlockToAir(mpos.toImmutable());
                        break;
                    }
                } else if (!first && block == Blocks.ICE) {
                    mpos.setPos(wx, y, wz);
                    if (SeasonASMHelper.getFloatTemperature(world, biome, mpos) >= 0.15f) {
                        ((BlockIceInvoker) Blocks.ICE).wf$turnIntoWater(world, mpos.toImmutable());
                        break;
                    }
                }
                first = false;
            }
        }
    }
}
