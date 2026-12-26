package com.cleanroommc.worldflow.mixin.aether;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import com.gildedgames.the_aether.world.biome.decoration.AetherGenFoilage;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Random;

/**
 * Prevents {@code AetherGenFoilage.generate} ({@code func_180709_b}) from probing unloaded
 * neighbor chunks on the server thread (20 supersedes in dim=4).
 */
@Mixin(value = AetherGenFoilage.class, remap = false)
public abstract class AetherGenFoilageMixin {

    @Shadow
    private IBlockState plantState;

    @Inject(method = "func_180709_b", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$guardFoilageUnloaded(World world, Random random, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (world == null || this.plantState == null) {
            cir.setReturnValue(false);
            return;
        }
        if (!world.isRemote && !ThreadLocalWorldView.isGenerating() && !world.isAreaLoaded(pos, 8)) {
            cir.setReturnValue(false);
        }
    }
}
