package com.cleanroommc.worldflow.mixin;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Random;

@Mixin(net.minecraft.world.gen.ChunkGeneratorHell.class)
public abstract class ChunkGeneratorHellMixin {
    @Shadow @Final @Mutable private Random rand;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void worldflow$threadLocalRand(CallbackInfo ci) {
        this.rand = new com.cleanroommc.worldflow.pipeline.util.ThreadLocalWorldRandom();
    }
}
