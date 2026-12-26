package com.cleanroommc.worldflow.mixin.otg;

import com.pg85.otg.common.LocalWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Bridge hook retained for profiling/OTG-Flow target; OTG-Flow owns structure
 * thread-safety, so the call runs directly on the worker (no serialized lane).
 */
@Mixin(targets = "com.pg85.otg.generator.ChunkProviderOTG", remap = false)
public abstract class ChunkProviderOTGStructuresMixin {

    @Redirect(
            method = "generate",
            at = @At(value = "INVOKE",
                    target = "Lcom/pg85/otg/common/LocalWorld;prepareDefaultStructures(IIZ)V"),
            remap = false)
    private void worldflow$prepareDefaultStructures(LocalWorld world, int x, int z, boolean flag) {
        world.prepareDefaultStructures(x, z, flag);
    }
}
