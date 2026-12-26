package com.cleanroommc.worldflow.mixin;

import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraftforge.fluids.BlockFluidClassic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents border fluid blocks on the server tick thread from synchronously probing
 * unloaded/in-flight neighbor chunks and forcing vanilla {@code provideChunk} overrides
 * (which accounted for 14/27 superseded in-flight pipeline chunks in trace 194905).
 */
@Mixin(value = BlockFluidClassic.class, remap = false)
public abstract class BlockFluidClassicMixin {

    @Inject(method = "canFlowInto", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$guardCanFlowIntoUnloaded(IBlockAccess world, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (world instanceof World) {
            World w = (World) world;
            if (!w.isRemote
                    && !com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.isGenerating()
                    && !w.isBlockLoaded(pos)) {
                cir.setReturnValue(false);
            }
        }
    }
}
