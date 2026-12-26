package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.ferreusveritas.dynamictrees.api.TreeHelper;
import net.minecraft.util.EnumFacing;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates {@code EnumFacing.values()} array cloning inside {@code TreeHelper.ageVolume}'s
 * per-leaf-voxel loop.
 */
@Mixin(value = TreeHelper.class, remap = false)
public abstract class DynamicTreesTreeHelperMixin {

    @Unique
    private static final EnumFacing[] WORLDFLOW_FACINGS = EnumFacing.values();

    @Redirect(
            method = "ageVolume(Lnet/minecraft/world/World;Lcom/ferreusveritas/dynamictrees/util/SimpleVoxmap;ILcom/ferreusveritas/dynamictrees/util/SafeChunkBounds;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/EnumFacing;values()[Lnet/minecraft/util/EnumFacing;", remap = true),
            remap = false,
            require = 0
    )
    private static EnumFacing[] worldflow$cachedFacings() {
        return WORLDFLOW_FACINGS;
    }
}
