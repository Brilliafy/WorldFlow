package com.cleanroommc.worldflow.mixin.lycanites;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents Lycanites spawner location queries on the server tick thread from probing
 * unloaded/in-flight chunks and forcing synchronous vanilla {@code provideChunk} overrides.
 */
@Mixin(targets = "com.lycanitesmobs.core.spawner.location.BlockSpawnLocation", remap = false)
public abstract class LycanitesSpawnLocationMixin {

    @Redirect(
            method = "getSpawnPositions",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/World;func_180495_p(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/state/IBlockState;"),
            remap = false)
    private IBlockState worldflow$guardGetBlockStateUnloaded(World world, BlockPos blockPos) {
        if (world != null
                && !world.isRemote
                && !ThreadLocalWorldView.isGenerating()
                && !world.isBlockLoaded(blockPos)) {
            return Blocks.AIR.getDefaultState();
        }
        return world.getBlockState(blockPos);
    }

    @Inject(method = "isValidBlock", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$guardIsValidUnloaded(World world, BlockPos blockPos, CallbackInfoReturnable<Boolean> cir) {
        if (world != null
                && !world.isRemote
                && !ThreadLocalWorldView.isGenerating()
                && !world.isBlockLoaded(blockPos)) {
            cir.setReturnValue(false);
        }
    }
}
