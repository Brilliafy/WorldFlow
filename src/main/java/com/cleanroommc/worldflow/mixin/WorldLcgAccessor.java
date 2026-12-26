package com.cleanroommc.worldflow.mixin;

import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Accessor for World.updateLCG (protected) used by tick optimizations.
 */
@Mixin(World.class)
public interface WorldLcgAccessor {
    @Accessor("updateLCG")
    int wf$getUpdateLCG();

    @Accessor("updateLCG")
    void wf$setUpdateLCG(int value);
}
