package com.cleanroommc.worldflow.mixin;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Random;

@Mixin(net.minecraft.world.gen.ChunkGeneratorFlat.class)
public abstract class ChunkGeneratorFlatMixin {
    @Shadow @Final @Mutable private Random random;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void worldflow$threadLocalRand(CallbackInfo ci) {
        this.random = new com.cleanroommc.worldflow.pipeline.util.ThreadLocalWorldRandom();
    }
}
