package com.cleanroommc.worldflow.mixin.fancymenu;

import com.cleanroommc.worldflow.pipeline.compat.FancyMenuResourceHelper;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.io.IOException;

/**
 * Fixes FancyMenu 2.14.9 FD leak in {@code AdvancedAnimation.canRenderFrameOf}:
 * it calls {@code IResourceManager.getResource(r)} every render frame and discards the
 * {@link IResource} without closing it, exhausting {@code ulimit -n = 4096} under ZGC
 * (~66s idle on the title screen -> {@code EMFILE} / {@code SIGABRT exitcode 6}).
 */
@Mixin(targets = "de.keksuccino.fancymenu.menu.animation.AdvancedAnimation", remap = false)
public abstract class FancyMenuAdvancedAnimationMixin {

    @Redirect(
            method = "canRenderFrameOf",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/resources/IResourceManager;func_110536_a(Lnet/minecraft/util/ResourceLocation;)Lnet/minecraft/client/resources/IResource;"
            ),
            remap = false,
            require = 0
    )
    private static IResource worldflow$checkAndCloseResource(IResourceManager manager, ResourceLocation location)
            throws IOException {
        return FancyMenuResourceHelper.getAndCloseResource(manager, location);
    }
}
