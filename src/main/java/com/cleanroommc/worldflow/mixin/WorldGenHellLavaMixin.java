package com.cleanroommc.worldflow.mixin;

import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.gen.feature.WorldGenHellLava;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Random;

/**
 * Prevents {@code WorldGenHellLava} from forcing synchronous {@code provideChunk()}
 * overrides on unloaded/in-flight Nether neighbor chunks during server-thread calls.
 */
@Mixin(WorldGenHellLava.class)
public abstract class WorldGenHellLavaMixin {

    @Inject(method = "generate", at = @At("HEAD"), cancellable = true)
    private void worldflow$guardUnloadedNeighbors(World worldIn, Random rand, BlockPos position,
                                                  CallbackInfoReturnable<Boolean> cir) {
        if (worldIn == null || worldIn.isRemote || !(worldIn instanceof WorldServer)) {
            return;
        }
        if (com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.isGenerating()) {
            return;
        }
        if (!worldIn.isAreaLoaded(position, 1)) {
            cir.setReturnValue(false);
        }
    }
}
