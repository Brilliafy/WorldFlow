package com.cleanroommc.worldflow.mixin.lostcities;

import mcjty.lostcities.dimensions.world.lost.BiomeInfo;
import mcjty.lostcities.varia.ChunkCoord;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(value = BiomeInfo.class, remap = false)
public abstract class BiomeInfoMixin {

    @Shadow
    private static Map<ChunkCoord, BiomeInfo> biomeInfoMap;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void worldflow$useConcurrentMap(CallbackInfo ci) {
        biomeInfoMap = new ConcurrentHashMap<>();
    }
}
