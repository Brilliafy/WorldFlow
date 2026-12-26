package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.ferreusveritas.dynamictrees.cells.LeafClusters;
import com.ferreusveritas.dynamictrees.util.SimpleVoxmap;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fixes a copy-paste bug in DynamicTrees 0.9.29 {@link LeafClusters#palm}:
 * it is a 3x3x3 voxmap whose center was set to {@code (3, 0, 3)} instead of
 * {@code (1, 0, 1)}, shifting every palm frond by (-2, 0, -2) away from the trunk
 * so {@code BlockDynamicLeaves.age()} immediately deletes the entire canopy.
 */
@Mixin(value = LeafClusters.class, remap = false)
public abstract class DynamicTreesLeafClustersMixin {

    @Shadow
    @Final
    public static SimpleVoxmap palm;

    @Inject(method = "<clinit>", at = @At("RETURN"), remap = false)
    private static void worldflow$fixPalmClusterCenter(CallbackInfo ci) {
        if (palm != null && palm.getLenX() == 3 && palm.getLenZ() == 3) {
            palm.setCenter(new BlockPos(1, 0, 1));
        }
    }
}
