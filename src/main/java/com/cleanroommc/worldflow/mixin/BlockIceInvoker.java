package com.cleanroommc.worldflow.mixin;

import net.minecraft.block.BlockIce;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Invoker for BlockIce.turnIntoWater (protected) used by SereneSeasons optimization.
 */
@Mixin(BlockIce.class)
public interface BlockIceInvoker {
    @Invoker("turnIntoWater")
    void wf$turnIntoWater(World world, BlockPos pos);
}
