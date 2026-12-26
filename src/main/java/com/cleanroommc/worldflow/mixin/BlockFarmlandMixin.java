package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.BlockFarmland;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents server-tick {@code BlockFarmland.hasWater} scans (+-4 XZ box) from probing
 * unloaded/in-flight neighbor chunks and forcing synchronous vanilla {@code provideChunk}
 * overrides (root cause of the floating 16x16 water slabs near 0,0).
 */
@Mixin(BlockFarmland.class)
public abstract class BlockFarmlandMixin {

    @Inject(method = "hasWater", at = @At("HEAD"), cancellable = true)
    private void worldflow$guardHasWaterUnloaded(World worldIn, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (worldIn != null && !worldIn.isRemote && !ThreadLocalWorldView.isGenerating()) {
            int bx = pos.getX();
            int by = pos.getY();
            int bz = pos.getZ();
            int lx = bx & 15;
            int lz = bz & 15;
            if ((lx < 4 || lx > 11 || lz < 4 || lz > 11)
                    && (!worldIn.isBlockLoaded(new BlockPos(bx - 4, by, bz - 4))
                    || !worldIn.isBlockLoaded(new BlockPos(bx + 4, by, bz - 4))
                    || !worldIn.isBlockLoaded(new BlockPos(bx - 4, by, bz + 4))
                    || !worldIn.isBlockLoaded(new BlockPos(bx + 4, by, bz + 4)))) {
                cir.setReturnValue(Boolean.FALSE);
            }
        }
    }
}
