package com.cleanroommc.worldflow.mixin.srp;

import com.cleanroommc.worldflow.pipeline.compat.srp.SrpScratch;

import com.dhanantry.scapeandrunparasites.entity.ai.misc.EntityParasiteBase;
import com.dhanantry.scapeandrunparasites.init.SRPSpawning;
import com.dhanantry.scapeandrunparasites.world.SRPSaveData;
import com.dhanantry.scapeandrunparasites.world.SRPWorldEntitySpawner;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.EntityLiving;
import net.minecraft.entity.EntitySpawnPlacementRegistry;
import net.minecraft.entity.IEntityLivingData;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.util.WeightedRandom;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.event.ForgeEventFactory;
import net.minecraftforge.fml.common.eventhandler.Event;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Eliminates per-attempt new Random() allocation, per-chunk BlockPos allocation in getRandomChunkPosition,
 * and unnecessary ChunkPos allocations for non-eligible chunks in SRPWorldEntitySpawner.
 */
@Mixin(value = SRPWorldEntitySpawner.class, remap = false)
public abstract class SRPWorldEntitySpawnerMixin {

    @Shadow @Final private static Set<ChunkPos> eligibleChunksForSpawning;

    /**
     * @author WorldFlow
     * @reason Use worldServerIn.rand instead of allocating new Random() on every spawn attempt.
     */
    @Overwrite
    @Nullable
    public static Biome.SpawnListEntry getSpawnListEntryForTypeAt(WorldServer worldServerIn, BlockPos pos) {
        List<Biome.SpawnListEntry> list = SRPSpawning.getSpawns(
                SRPSaveData.get(worldServerIn).getEvolutionPhase(worldServerIn.provider.getDimension()));
        return list != null && !list.isEmpty() ? WeightedRandom.getRandomItem(worldServerIn.rand, list) : null;
    }

    /**
     * @author WorldFlow
     * @reason Zero-alloc chunk height lookup, skip ChunkPos alloc for ineligible chunks, reuse MutableBlockPos.
     */
    @Overwrite
    public static int findChunksForSpawning(WorldServer worldServerIn, boolean spawnHostileMobs,
                                            boolean spawnPeacefulMobs, boolean spawnOnSetTickRate) {
        if (!spawnHostileMobs && !spawnPeacefulMobs) {
            return 0;
        }
        eligibleChunksForSpawning.clear();
        List<EntityPlayer> players = worldServerIn.playerEntities;
        for (int p = 0; p < players.size(); p++) {
            EntityPlayer entityplayer = players.get(p);
            if (entityplayer.isSpectator()) continue;
            int px = MathHelper.floor(entityplayer.posX / 16.0);
            int pz = MathHelper.floor(entityplayer.posZ / 16.0);
            for (int dx = -7; dx <= 7; dx++) {
                int cx = px + dx;
                for (int dz = -7; dz <= 7; dz++) {
                    int cz = pz + dz;
                    PlayerChunkMapEntry entry = worldServerIn.getPlayerChunkMap().getEntry(cx, cz);
                    if (entry == null || !entry.isSentToPlayers()) continue;
                    ChunkPos chunkpos = new ChunkPos(cx, cz);
                    if (!worldServerIn.getWorldBorder().contains(chunkpos)) continue;
                    eligibleChunksForSpawning.add(chunkpos);
                }
            }
        }
        if (eligibleChunksForSpawning.isEmpty()) {
            return 0;
        }
        int spawnedTotal = 0;
        BlockPos spawnPoint = worldServerIn.getSpawnPoint();
        ArrayList<ChunkPos> shuffled = new ArrayList<>(eligibleChunksForSpawning);
        Collections.shuffle(shuffled, worldServerIn.rand);
        BlockPos.MutableBlockPos mpos = SrpScratch.MUTABLE_POS.get();
        BlockPos.MutableBlockPos mpos2 = SrpScratch.MUTABLE_POS_2.get();
        Random rand = worldServerIn.rand;
        int dim = worldServerIn.provider.getDimension();
        List<Biome.SpawnListEntry> phaseSpawns = SRPSpawning.getSpawns(SRPSaveData.get(worldServerIn).getEvolutionPhase(dim));
        if (phaseSpawns == null || phaseSpawns.isEmpty()) {
            return 0;
        }

        chunkLoop:
        for (int ci = 0; ci < shuffled.size(); ci++) {
            ChunkPos cp = shuffled.get(ci);
            Chunk chunk = worldServerIn.getChunk(cp.x, cp.z);
            int bx = (cp.x << 4) + rand.nextInt(16);
            int bz = (cp.z << 4) + rand.nextInt(16);
            int top = MathHelper.roundUp(chunk.getHeightValue(bx & 15, bz & 15) + 1, 16);
            int by = rand.nextInt(Math.max(1, top > 0 ? top : chunk.getTopFilledSegment() + 15));
            mpos2.setPos(bx, by, bz);
            IBlockState iblockstate = chunk.getBlockState(bx, by, bz);
            if (iblockstate.isNormalCube()) continue;
            int packSpawned = 0;
            for (int k2 = 0; k2 < 3; k2++) {
                int lx = bx;
                int ly = by;
                int lz = bz;
                Biome.SpawnListEntry spawnEntry = null;
                IEntityLivingData livingData = null;
                int groupSize = MathHelper.ceil(rand.nextDouble() * 4.0);
                for (int i4 = 0; i4 < groupSize; i4++) {
                    lx += rand.nextInt(6) - rand.nextInt(6);
                    ly += rand.nextInt(1) - rand.nextInt(1);
                    lz += rand.nextInt(6) - rand.nextInt(6);
                    mpos.setPos(lx, ly, lz);
                    float fx = (float) lx + 0.5f;
                    float fz = (float) lz + 0.5f;
                    if (worldServerIn.isAnyPlayerWithinRangeAt(fx, ly, fz, 24.0)
                            || spawnPoint.distanceSq(fx, ly, fz) < 576.0) {
                        continue;
                    }
                    if (spawnEntry == null) {
                        spawnEntry = WeightedRandom.getRandomItem(rand, phaseSpawns);
                        if (spawnEntry == null) break;
                    }
                    EntityLiving.SpawnPlacementType placement = EntitySpawnPlacementRegistry.getPlacementForEntity(spawnEntry.entityClass);
                    if (!worldServerIn.getWorldBorder().contains(mpos) || !placement.canSpawnAt(worldServerIn, mpos)) {
                        continue;
                    }
                    EntityParasiteBase entityliving;
                    try {
                        entityliving = (EntityParasiteBase) spawnEntry.newInstance(worldServerIn);
                        entityliving.canSpawnSpawn = true;
                    } catch (Exception exception) {
                        return spawnedTotal;
                    }
                    entityliving.setLocationAndAngles(fx, ly, fz, rand.nextFloat() * 360.0f, 0.0f);
                    Event.Result canSpawn = ForgeEventFactory.canEntitySpawn(entityliving, worldServerIn, fx, ly, fz, false);
                    if (canSpawn == Event.Result.ALLOW || (canSpawn == Event.Result.DEFAULT && entityliving.getCanSpawnHere() && entityliving.isNotColliding())) {
                        if (!ForgeEventFactory.doSpecialSpawn(entityliving, worldServerIn, fx, ly, fz)) {
                            livingData = entityliving.onInitialSpawn(worldServerIn.getDifficultyForLocation(mpos), livingData);
                        }
                        if (entityliving.isNotColliding()) {
                            packSpawned++;
                            worldServerIn.spawnEntity(entityliving);
                        } else {
                            entityliving.setDead();
                        }
                        if (packSpawned >= ForgeEventFactory.getMaxSpawnPackSize(entityliving)) {
                            spawnedTotal += packSpawned;
                            continue chunkLoop;
                        }
                    }
                    spawnedTotal += packSpawned;
                }
            }
        }
        return spawnedTotal;
    }
}
