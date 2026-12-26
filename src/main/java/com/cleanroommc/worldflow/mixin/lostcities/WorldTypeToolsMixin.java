package com.cleanroommc.worldflow.mixin.lostcities;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import mcjty.lostcities.config.LostCityProfile;
import mcjty.lostcities.dimensions.world.LostCityChunkGenerator;
import mcjty.lostcities.dimensions.world.WorldTypeTools;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(value = WorldTypeTools.class, remap = false)
public abstract class WorldTypeToolsMixin {

    @Shadow
    private static Map<Integer, LostCityProfile> profileMap;

    @Shadow
    private static Map<Integer, WeakReference<LostCityChunkGenerator>> chunkGeneratorMap;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void worldflow$useConcurrentMaps(CallbackInfo ci) {
        profileMap = new ConcurrentHashMap<>();
        chunkGeneratorMap = new ConcurrentHashMap<>();
    }

    @Inject(method = "registerChunkGenerator", at = @At("HEAD"), cancellable = true)
    private static void worldflow$skipWorkerRegister(Integer dimension, LostCityChunkGenerator chunkGenerator, CallbackInfo ci) {
        if (ThreadLocalWorldView.isGenerating() || Thread.currentThread().getName().startsWith("WorldFlow-")) {
            ci.cancel();
        }
    }
}
