package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.ferreusveritas.dynamictrees.util.SafeChunkBounds;
import com.ferreusveritas.dynamictrees.worldgen.BiomeDataBase;
import com.ferreusveritas.dynamictrees.worldgen.TreeGenerator;
import com.ferreusveritas.dynamictrees.worldgen.WorldGeneratorTrees;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.gen.IChunkGenerator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Predicate;

/**
 * Guards {@code WorldGeneratorTrees.flatWorldsDecoration} (a plain {@link java.util.HashMap})
 * against concurrent races, skips {@code dimensionForceGeneration.stream()} on all non-flat
 * worlds, and reuses a single stateless {@link WorldGeneratorTrees.GroundFinder} instance
 * instead of allocating one per Poisson disc.
 */
@Mixin(value = WorldGeneratorTrees.class, remap = false)
public abstract class DynamicTreesWorldGeneratorTreesMixin {

    @Shadow @Final private static Map<Integer, Boolean> flatWorldsDecoration;
    @Shadow public static List<Predicate<World>> dimensionForceGeneration;

    @Shadow
    private static boolean isFlatWorldDecorated(World world) {
        throw new AssertionError();
    }

    @Unique
    private static final WorldGeneratorTrees.GroundFinder WORLDFLOW_GROUND_FINDER =
            new WorldGeneratorTrees.GroundFinder();

    /**
     * @author WorldFlow
     * @reason Check WorldType.FLAT before streaming dimensionForceGeneration, keep flat-world
     *         cache synchronized, and reuse stateless GroundFinder per Poisson disc.
     */
    @Overwrite
    public void generate(Random randomUnused, int chunkX, int chunkZ, World world,
                         IChunkGenerator chunkGenerator, IChunkProvider chunkProvider) {
        if (world.getWorldType() == WorldType.FLAT) {
            boolean forced = false;
            List<Predicate<World>> preds = dimensionForceGeneration;
            for (int i = 0, n = preds.size(); i < n; i++) {
                if (preds.get(i).test(world)) {
                    forced = true;
                    break;
                }
            }
            if (!forced) {
                int dim = world.provider.getDimension();
                Boolean decorated;
                synchronized (flatWorldsDecoration) {
                    decorated = flatWorldsDecoration.computeIfAbsent(dim, d -> isFlatWorldDecorated(world));
                }
                if (!decorated) {
                    return;
                }
            }
        }
        TreeGenerator treeGenerator = TreeGenerator.getTreeGenerator();
        BiomeDataBase dbase = treeGenerator.getBiomeDataBase(world);
        if (dbase != TreeGenerator.DIMENSIONBLACKLISTED) {
            SafeChunkBounds safeBounds = new SafeChunkBounds(world, new ChunkPos(chunkX, chunkZ));
            treeGenerator.getCircleProvider()
                    .getPoissonDiscs(world, chunkX, 0, chunkZ)
                    .forEach(c -> treeGenerator.makeTree(world, dbase, c, WORLDFLOW_GROUND_FINDER, safeBounds));
        }
    }
}
