package com.cleanroommc.worldflow.mixin.lostcities;

import mcjty.lostcities.dimensions.world.lost.Railway;
import mcjty.lostcities.varia.ChunkCoord;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(value = Railway.class, remap = false)
public abstract class RailwayMixin {

    @Shadow
    private static Map<ChunkCoord, Railway.RailChunkInfo> railInfo;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void worldflow$useConcurrentMap(CallbackInfo ci) {
        railInfo = new ConcurrentHashMap<>();
    }
}
