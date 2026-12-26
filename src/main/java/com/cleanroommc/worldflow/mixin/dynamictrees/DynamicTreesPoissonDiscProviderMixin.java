package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.cleanroommc.worldflow.pipeline.compat.DynamicTreesDiscCache;
import com.ferreusveritas.dynamictrees.systems.poissondisc.PoissonDisc;
import com.ferreusveritas.dynamictrees.systems.poissondisc.PoissonDiscChunkSet;
import com.ferreusveritas.dynamictrees.systems.poissondisc.PoissonDiscProvider;
import net.minecraft.util.math.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;

/**
 * Connects each worker's local {@link PoissonDiscProvider} to {@link DynamicTreesDiscCache}
 * so solved 16-byte chunk disc sets are reused across all workers instead of re-solving
 * neighbor chunks up to 8x.
 */
@Mixin(value = PoissonDiscProvider.class, remap = false)
public abstract class DynamicTreesPoissonDiscProviderMixin {

    @Shadow @Final private HashMap<ChunkPos, PoissonDiscChunkSet> chunkDiscs;

    /**
     * @author WorldFlow
     * @reason Check cross-worker canonical byte[16] cache on local miss before creating an unsolved set.
     */
    @Overwrite
    private PoissonDiscChunkSet getChunkDiscSet(int chunkX, int chunkZ) {
        ChunkPos key = new ChunkPos(chunkX, chunkZ);
        PoissonDiscChunkSet cSet = this.chunkDiscs.get(key);
        if (cSet != null) {
            return cSet;
        }
        byte[] shared = DynamicTreesDiscCache.get(chunkX, chunkZ);
        if (shared != null) {
            cSet = new PoissonDiscChunkSet(shared);
        } else {
            cSet = new PoissonDiscChunkSet();
        }
        this.chunkDiscs.put(key, cSet);
        return cSet;
    }

    @Inject(method = "generatePoissonDiscs", at = @At("RETURN"), cancellable = true, remap = false)
    private void worldflow$publishSharedDiscs(Random random, int chunkX, int chunkZ,
                                              CallbackInfoReturnable<List<PoissonDisc>> cir) {
        PoissonDiscChunkSet cSet = this.getChunkDiscSet(chunkX, chunkZ);
        byte[] data = cSet.getDiscData();
        byte[] canonical = DynamicTreesDiscCache.publishOrGet(chunkX, chunkZ, data);
        if (canonical != null && canonical != data) {
            cSet.setDiscData(canonical);
            cir.setReturnValue(cSet.getDiscs(new ArrayList<>(16), chunkX, chunkZ));
        }
    }

    @Inject(method = "setChunkPoissonData", at = @At("RETURN"), remap = false)
    private void worldflow$shareLoadedDiscs(int chunkX, int chunkY, int chunkZ, byte[] circleData, CallbackInfo ci) {
        DynamicTreesDiscCache.putOverwrite(chunkX, chunkZ, circleData);
    }
}
