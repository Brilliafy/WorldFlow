package com.cleanroommc.worldflow.mixin.lostcities;

import mcjty.lostcities.dimensions.world.lost.Highway;
import mcjty.lostcities.varia.ChunkCoord;
import net.minecraft.world.gen.NoiseGeneratorPerlin;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(value = Highway.class, remap = false)
public abstract class HighwayMixin {

    @Shadow
    private static NoiseGeneratorPerlin perlinX;

    @Shadow
    private static NoiseGeneratorPerlin perlinZ;

    @Shadow
    private static Map<ChunkCoord, Integer> xHighwayLevelCache;

    @Shadow
    private static Map<ChunkCoord, Integer> zHighwayLevelCache;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void worldflow$useConcurrentMaps(CallbackInfo ci) {
        xHighwayLevelCache = new ConcurrentHashMap<>();
        zHighwayLevelCache = new ConcurrentHashMap<>();
    }

    @Inject(method = "makePerlin", at = @At("HEAD"), cancellable = true)
    private static void worldflow$syncMakePerlin(long seed, CallbackInfo ci) {
        if (perlinX != null && perlinZ != null) {
            ci.cancel();
            return;
        }
        synchronized (Highway.class) {
            if (perlinX == null) {
                perlinX = new NoiseGeneratorPerlin(new Random(seed), 4);
            }
            if (perlinZ == null) {
                perlinZ = new NoiseGeneratorPerlin(new Random(seed ^ 0x346762DBL), 4);
            }
        }
        ci.cancel();
    }
}
