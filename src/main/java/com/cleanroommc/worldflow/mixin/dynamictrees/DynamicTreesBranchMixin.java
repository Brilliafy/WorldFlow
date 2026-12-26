package com.cleanroommc.worldflow.mixin.dynamictrees;

import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents DynamicTrees border branches on the server tick thread from probing unloaded
 * or in-flight neighbor chunks during {@code getSideConnectionRadius}.
 */
@Mixin(targets = {
        "com.ferreusveritas.dynamictrees.blocks.BlockBranchBasic",
        "com.ferreusveritas.dynamictrees.blocks.BlockBranchThick"
}, remap = false)
public abstract class DynamicTreesBranchMixin {

    @Inject(method = "getSideConnectionRadius", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$guardConnectionUnloaded(IBlockAccess blockAccess, BlockPos pos, int radius, EnumFacing side,
            CallbackInfoReturnable<Integer> cir) {
        if (blockAccess instanceof World) {
            World w = (World) blockAccess;
            if (!w.isRemote
                    && !com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.isGenerating()
                    && !w.isBlockLoaded(pos.offset(side))) {
                cir.setReturnValue(0);
            }
        }
    }
}
