package com.cleanroommc.worldflow.mixin.lostcities;

import com.cleanroommc.worldflow.pipeline.compat.BoundedLruMap;
import mcjty.lostcities.api.IChunkPrimerFactory;
import mcjty.lostcities.dimensions.world.ChunkHeightmap;
import mcjty.lostcities.dimensions.world.LostCityChunkGenerator;
import mcjty.lostcities.varia.ChunkCoord;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkPrimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.Map;

/**
 * Fixes Lost Cities' unbounded {@code cachedPrimers} (~128 KiB per chunk, zero eviction)
 * and {@code cachedHeightmaps} memory leaks and unsynchronized {@code HashMap} races by
 * swapping both to thread-safe bounded LRU caches (512 primers / 2,048 heightmaps).
 */
@Mixin(value = LostCityChunkGenerator.class, remap = false)
public abstract class LostCityChunkGeneratorMixin {

    @Shadow private Map<ChunkCoord, ChunkPrimer> cachedPrimers;
    @Shadow private Map<ChunkCoord, ChunkHeightmap> cachedHeightmaps;

    @Unique
    private void worldflow$installBoundedCaches() {
        this.cachedPrimers = Collections.synchronizedMap(new BoundedLruMap<>(512));
        this.cachedHeightmaps = Collections.synchronizedMap(new BoundedLruMap<>(2048));
    }

    @Inject(method = "<init>(Lnet/minecraft/world/World;Lmcjty/lostcities/api/IChunkPrimerFactory;)V", at = @At("RETURN"), remap = false)
    private void worldflow$boundedCachesFactory(World worldIn, IChunkPrimerFactory factory, CallbackInfo ci) {
        worldflow$installBoundedCaches();
    }

    @Inject(method = "<init>(Lnet/minecraft/world/World;J)V", at = @At("RETURN"), remap = false)
    private void worldflow$boundedCachesSeed(World worldIn, long seed, CallbackInfo ci) {
        worldflow$installBoundedCaches();
    }
}
