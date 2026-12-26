package com.cleanroommc.worldflow.mixin.charm;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraftforge.event.terraingen.DecorateBiomeEvent;
import net.minecraftforge.event.terraingen.PopulateChunkEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import svenhjol.charm.world.decorator.outer.Barrels;
import svenhjol.charm.world.decorator.outer.Crops;
import svenhjol.charm.world.decorator.outer.Erosion;
import svenhjol.charm.world.decorator.outer.Flowers;
import svenhjol.charm.world.decorator.outer.Lights;
import svenhjol.charm.world.decorator.outer.Mobs;
import svenhjol.charm.world.decorator.outer.Mushrooms;
import svenhjol.charm.world.decorator.outer.Pumpkins;
import svenhjol.charm.world.decorator.outer.Trees;
import svenhjol.charm.world.feature.VillageDecorations;
import svenhjol.meson.decorator.MesonOuterDecorator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Charm tracks villages in static {@code HashMap}/{@code ArrayList} fields that are
 * written from {@code PopulateChunkEvent.Populate} and read from
 * {@code DecorateBiomeEvent.Decorate}. Swaps backing containers to concurrent ones and
 * maintains a secondary {@code dim -> villageSeed -> Set<ChunkPos>} index so
 * {@code onDecorate} runs in O(villageSize) instead of scanning every village chunk
 * in the entire dimension.
 */
@Mixin(value = VillageDecorations.class, remap = false)
public class CharmVillageDecorationsMixin {

    @Shadow public static double cropsChance;
    @Shadow public static double flowersChance;
    @Shadow public static double lightsChance;
    @Shadow public static double mobsChance;
    @Shadow public static double barrelsChance;
    @Shadow public static double pumpkinsChance;
    @Shadow public static double treesChance;
    @Shadow public static double mushroomsChance;
    @Shadow public static boolean zombieVillageErosion;
    @Shadow public static Map<Integer, Map<ChunkPos, Long>> villageChunks;
    @Shadow public static List<ChunkPos> villageInfested;

    @Unique
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Set<ChunkPos>>> WORLDFLOW_BY_SEED =
            new ConcurrentHashMap<>();

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void worldflow$concurrentContainers(CallbackInfo ci) {
        villageChunks = new ConcurrentHashMap<>(villageChunks);
        villageInfested = Collections.synchronizedList(new ArrayList<>(villageInfested));
    }

    /** Ensure the per-dimension map exists and is concurrent before Charm fills it. */
    @Inject(method = "onPopulate", at = @At("HEAD"))
    private static void worldflow$concurrentDimensionMap(PopulateChunkEvent.Populate event, CallbackInfo ci) {
        if (event == null || event.getWorld() == null || event.getWorld().provider == null) {
            return;
        }
        int dim = event.getWorld().provider.getDimension();
        Map<ChunkPos, Long> map = villageChunks.get(dim);
        if (map == null) {
            villageChunks.putIfAbsent(dim, new ConcurrentHashMap<>());
        } else if (!(map instanceof ConcurrentHashMap)) {
            villageChunks.put(dim, new ConcurrentHashMap<>(map));
        }
    }

    @Inject(method = "onPopulate", at = @At("RETURN"))
    private static void worldflow$indexVillageChunk(PopulateChunkEvent.Populate event, CallbackInfo ci) {
        if (event == null || !event.isHasVillageGenerated() || event.getWorld() == null || event.getWorld().provider == null) {
            return;
        }
        int dim = event.getWorld().provider.getDimension();
        Map<ChunkPos, Long> dimMap = villageChunks.get(dim);
        if (dimMap == null) {
            return;
        }
        ChunkPos chunk = new ChunkPos(event.getChunkX(), event.getChunkZ());
        Long seed = dimMap.get(chunk);
        if (seed != null) {
            WORLDFLOW_BY_SEED
                    .computeIfAbsent(dim, k -> new ConcurrentHashMap<>())
                    .computeIfAbsent(seed, k -> ConcurrentHashMap.newKeySet())
                    .add(chunk);
        }
    }

    /**
     * @author WorldFlow
     * @reason O(villageSize) lookup via secondary dim->seed index instead of O(allVillageChunks) scan.
     */
    @Overwrite
    public void onDecorate(DecorateBiomeEvent.Decorate event) {
        if (event.getType() != DecorateBiomeEvent.Decorate.EventType.FLOWERS) {
            return;
        }
        World world = event.getWorld();
        int dim = world.provider.getDimension();
        Map<ChunkPos, Long> dimMap = villageChunks.get(dim);
        if (dimMap == null) {
            return;
        }
        ChunkPos chunk = event.getChunkPos();
        Long villageSeedObj = dimMap.get(chunk);
        if (villageSeedObj == null) {
            return;
        }
        long villageSeed = villageSeedObj;
        BlockPos pos = new BlockPos(chunk.x << 4, 0, chunk.z << 4);
        Random eventRand = event.getRand();
        Random rand = new Random(villageSeed);

        List<ChunkPos> chunks;
        ConcurrentHashMap<Long, Set<ChunkPos>> bySeed = WORLDFLOW_BY_SEED.get(dim);
        Set<ChunkPos> indexed = bySeed != null ? bySeed.get(villageSeedObj) : null;
        if (indexed != null && !indexed.isEmpty()) {
            chunks = new ArrayList<>(indexed);
        } else {
            chunks = new ArrayList<>();
            for (Map.Entry<ChunkPos, Long> e : dimMap.entrySet()) {
                if (e.getValue() == villageSeed) {
                    chunks.add(e.getKey());
                }
            }
        }

        List<MesonOuterDecorator> decorators = new ArrayList<>(9);
        if ((double) rand.nextFloat() <= flowersChance) {
            decorators.add(new Flowers(world, pos, rand, chunks));
        }
        if ((double) rand.nextFloat() <= lightsChance) {
            decorators.add(new Lights(world, pos, eventRand, chunks));
        }
        if ((double) rand.nextFloat() <= mobsChance) {
            decorators.add(new Mobs(world, pos, eventRand, chunks));
        }
        if ((double) rand.nextFloat() <= cropsChance) {
            decorators.add(new Crops(world, pos, eventRand, chunks));
        }
        if ((double) rand.nextFloat() <= barrelsChance) {
            decorators.add(new Barrels(world, pos, eventRand, chunks));
        }
        if ((double) rand.nextFloat() <= pumpkinsChance) {
            decorators.add(new Pumpkins(world, pos, eventRand, chunks));
        }
        if ((double) rand.nextFloat() <= treesChance) {
            decorators.add(new Trees(world, pos, eventRand, chunks));
        }
        if ((double) rand.nextFloat() <= mushroomsChance) {
            decorators.add(new Mushrooms(world, pos, eventRand, chunks));
        }
        if (zombieVillageErosion && villageInfested.contains(chunk)) {
            decorators.add(new Erosion(world, pos, rand, chunks));
        }
        for (int i = 0, n = decorators.size(); i < n; i++) {
            decorators.get(i).generate();
        }
        dimMap.remove(chunk);
        if (indexed != null) {
            indexed.remove(chunk);
            if (indexed.isEmpty() && bySeed != null) {
                bySeed.remove(villageSeedObj, indexed);
            }
        }
    }
}
