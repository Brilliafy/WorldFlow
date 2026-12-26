package com.cleanroommc.worldflow.mixin.lostcities;

import mcjty.lostcities.dimensions.world.lost.CitySphere;
import mcjty.lostcities.varia.ChunkCoord;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(value = CitySphere.class, remap = false)
public abstract class CitySphereMixin {

    @Shadow
    private static Map<ChunkCoord, CitySphere> citySphereCache;

    @Unique
    private static volatile List<ResourceLocation> worldflow$sortedBiomeKeys = Collections.emptyList();
    @Unique
    private static volatile int worldflow$sortedBiomeCount = -1;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void worldflow$useConcurrentMap(CallbackInfo ci) {
        citySphereCache = new ConcurrentHashMap<>();
    }

    /**
     * Avoid copying and sorting the entire Forge biome registry (500+ keys) on every CitySphere creation.
     */
    @Redirect(
            method = "getCitySphere",
            at = @At(value = "INVOKE", target = "Ljava/util/List;sort(Ljava/util/Comparator;)V"),
            remap = false,
            require = 0
    )
    private static void worldflow$skipRepeatedBiomeKeySort(List<ResourceLocation> list, Comparator<ResourceLocation> cmp) {
        Set<ResourceLocation> keys = ForgeRegistries.BIOMES.getKeys();
        int curSize = keys.size();
        List<ResourceLocation> cached = worldflow$sortedBiomeKeys;
        if (worldflow$sortedBiomeCount != curSize || cached.isEmpty()) {
            ArrayList<ResourceLocation> sorted = new ArrayList<>(keys);
            sorted.sort(cmp);
            cached = sorted;
            worldflow$sortedBiomeKeys = cached;
            worldflow$sortedBiomeCount = curSize;
        }
        list.clear();
        list.addAll(cached);
    }
}
