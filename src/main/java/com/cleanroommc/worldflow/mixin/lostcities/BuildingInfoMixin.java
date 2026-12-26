package com.cleanroommc.worldflow.mixin.lostcities;

import mcjty.lostcities.api.LostChunkCharacteristics;
import mcjty.lostcities.dimensions.world.lost.BuildingInfo;
import mcjty.lostcities.varia.ChunkCoord;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(value = BuildingInfo.class, remap = false)
public abstract class BuildingInfoMixin {

    @Shadow
    private static Map<ChunkCoord, BuildingInfo> buildingInfoMap;

    @Shadow
    private static Map<ChunkCoord, LostChunkCharacteristics> cityInfoMap;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void worldflow$useConcurrentMaps(CallbackInfo ci) {
        // Plain get/put on ConcurrentHashMap avoids Recursive update exceptions during recursive neighbor lookups.
        buildingInfoMap = new ConcurrentHashMap<>();
        cityInfoMap = new ConcurrentHashMap<>();
    }
}
