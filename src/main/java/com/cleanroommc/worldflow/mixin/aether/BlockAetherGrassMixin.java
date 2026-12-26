package com.cleanroommc.worldflow.mixin.aether;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import com.gildedgames.the_aether.blocks.natural.BlockAetherGrass;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Random;

/**
 * Prevents {@code BlockAetherGrass.updateTick} ({@code func_180650_b}) on the server tick
 * thread from probing unloaded/in-flight neighbor chunks (52 supersedes in dim=4).
 */
@Mixin(value = BlockAetherGrass.class, remap = false)
public abstract class BlockAetherGrassMixin {

    @Inject(method = "func_180650_b", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$guardAetherGrassUnloaded(World world, BlockPos pos, IBlockState state, Random rand, CallbackInfo ci) {
        if (world != null && !world.isRemote && !ThreadLocalWorldView.isGenerating()
                && !world.isAreaLoaded(pos, 3)) {
            ci.cancel();
        }
    }
}
