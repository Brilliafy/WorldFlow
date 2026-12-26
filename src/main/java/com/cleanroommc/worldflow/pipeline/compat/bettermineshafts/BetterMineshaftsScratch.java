package com.cleanroommc.worldflow.pipeline.compat.bettermineshafts;

import com.yungnickyoung.minecraft.bettermineshafts.world.generator.MineshaftVariantSettings;
import com.yungnickyoung.minecraft.bettermineshafts.world.generator.MineshaftVariants;
import net.minecraft.block.BlockCactus;
import net.minecraft.block.BlockSnow;
import net.minecraft.block.BlockVine;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.biome.Biome;
import net.minecraftforge.common.BiomeDictionary;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Standalone constants, caches, and ThreadLocal MutableBlockPos for BetterMineshafts mixins.
 */
public final class BetterMineshaftsScratch {

    public static final ThreadLocal<BlockPos.MutableBlockPos> MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    public static final IBlockState AIR = Blocks.AIR.getDefaultState();
    public static final IBlockState SNOW_1 = Blocks.SNOW_LAYER.getDefaultState().withProperty(BlockSnow.LAYERS, 1);
    public static final IBlockState SNOW_2 = Blocks.SNOW_LAYER.getDefaultState().withProperty(BlockSnow.LAYERS, 2);
    public static final IBlockState CACTUS_0 = Blocks.CACTUS.getDefaultState().withProperty(BlockCactus.AGE, 0);
    public static final IBlockState DEAD_BUSH = Blocks.DEADBUSH.getDefaultState();
    public static final IBlockState RED_MUSHROOM = Blocks.RED_MUSHROOM.getDefaultState();
    public static final IBlockState BROWN_MUSHROOM = Blocks.BROWN_MUSHROOM.getDefaultState();

    public static final IBlockState VINE_NORTH = Blocks.VINE.getDefaultState().withProperty(BlockVine.NORTH, Boolean.TRUE);
    public static final IBlockState VINE_EAST = Blocks.VINE.getDefaultState().withProperty(BlockVine.EAST, Boolean.TRUE);
    public static final IBlockState VINE_SOUTH = Blocks.VINE.getDefaultState().withProperty(BlockVine.SOUTH, Boolean.TRUE);
    public static final IBlockState VINE_WEST = Blocks.VINE.getDefaultState().withProperty(BlockVine.WEST, Boolean.TRUE);

    private static final ConcurrentHashMap<Biome, MineshaftVariantSettings> VARIANT_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Biome, Boolean> OCEAN_OR_BEACH_CACHE = new ConcurrentHashMap<>();

    public static boolean isOceanOrBeach(Biome biome) {
        Boolean cached = OCEAN_OR_BEACH_CACHE.get(biome);
        if (cached != null) return cached.booleanValue();
        boolean result = BiomeDictionary.hasType(biome, BiomeDictionary.Type.OCEAN)
                || BiomeDictionary.hasType(biome, BiomeDictionary.Type.BEACH);
        OCEAN_OR_BEACH_CACHE.putIfAbsent(biome, Boolean.valueOf(result));
        return result;
    }

    public static MineshaftVariantSettings getVariant(Biome biome) {
        MineshaftVariantSettings cached = VARIANT_CACHE.get(biome);
        if (cached != null) return cached;
        MineshaftVariantSettings settings = MineshaftVariants.get().getDefault();
        for (MineshaftVariantSettings variant : MineshaftVariants.get().getVariants()) {
            boolean found = false;
            for (List<BiomeDictionary.Type> tagList : variant.biomeTags) {
                found = true;
                for (BiomeDictionary.Type tag : tagList) {
                    if (!BiomeDictionary.hasType(biome, tag)) {
                        found = false;
                        break;
                    }
                }
                if (found) break;
            }
            if (found) {
                settings = variant;
                break;
            }
        }
        VARIANT_CACHE.putIfAbsent(biome, settings);
        return settings;
    }

    public static IBlockState vineStateFor(EnumFacing dir) {
        switch (dir) {
            case NORTH: return VINE_NORTH;
            case EAST: return VINE_EAST;
            case SOUTH: return VINE_SOUTH;
            case WEST: return VINE_WEST;
            default: return Blocks.VINE.getDefaultState();
        }
    }

    private BetterMineshaftsScratch() {
    }
}
