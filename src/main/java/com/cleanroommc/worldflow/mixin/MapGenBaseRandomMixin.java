package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.pipeline.util.ThreadLocalWorldRandom;
import net.minecraft.world.gen.MapGenBase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Random;

/** MapGenBase.rand is shared and seeded per generate() call; make it thread-local. */
@Mixin(MapGenBase.class)
public abstract class MapGenBaseRandomMixin {
    @Shadow
    protected Random rand;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void worldflow$threadLocalMapGenRand(CallbackInfo ci) {
        this.rand = new ThreadLocalWorldRandom();
    }
}
