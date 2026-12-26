package com.cleanroommc.worldflow.mixin.bettermineshafts;

import com.cleanroommc.worldflow.pipeline.compat.bettermineshafts.BetterMineshaftsScratch;

import com.yungnickyoung.minecraft.bettermineshafts.world.MapGenBetterMineshaft;
import com.yungnickyoung.minecraft.bettermineshafts.world.generator.MineshaftVariantSettings;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.structure.MapGenMineshaft;
import net.minecraft.world.gen.structure.StructureStart;
import net.minecraftforge.common.BiomeDictionary;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Caches Biome -> MineshaftVariantSettings and OCEAN/BEACH checks while staying
 * 100% compatible with FermiumMixins' MapGenBetterMineshaft_PerformanceMixin and
 * MapGenBetterMineshaft_BiomeBlacklistMixin on canSpawnStructureAtCoords.
 */
@Mixin(value = MapGenBetterMineshaft.class, remap = true)
public abstract class MapGenBetterMineshaftMixin extends MapGenMineshaft {

    @Redirect(
            method = "canSpawnStructureAtCoords",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/common/BiomeDictionary;hasType(Lnet/minecraft/world/biome/Biome;Lnet/minecraftforge/common/BiomeDictionary$Type;)Z",
                    remap = false
            )
    )
    private boolean wf$cachedOceanOrBeachCheck(Biome biome, BiomeDictionary.Type type) {
        if (type == BiomeDictionary.Type.OCEAN || type == BiomeDictionary.Type.BEACH) {
            return BetterMineshaftsScratch.isOceanOrBeach(biome);
        }
        return BiomeDictionary.hasType(biome, type);
    }

    /**
     * @author WorldFlow
     * @reason ThreadLocal MutableBlockPos and O(1) cached Biome -> MineshaftVariantSettings lookup.
     */
    @Overwrite
    protected StructureStart getStructureStart(int chunkX, int chunkZ) {
        BlockPos.MutableBlockPos mpos = BetterMineshaftsScratch.MUTABLE_POS.get();
        mpos.setPos((chunkX << 4) + 8, 64, (chunkZ << 4) + 8);
        Biome biome = this.world.getBiome(mpos);
        MineshaftVariantSettings settings = BetterMineshaftsScratch.getVariant(biome);
        return new MapGenBetterMineshaft.Start(this.world, this.rand, chunkX, chunkZ, settings);
    }
}
