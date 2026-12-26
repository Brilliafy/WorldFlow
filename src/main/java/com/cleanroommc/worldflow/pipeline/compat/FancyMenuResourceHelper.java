package com.cleanroommc.worldflow.pipeline.compat;

import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;

import java.io.IOException;

/**
 * Helper called by FancyMenu FD-leak mixins. Kept outside {@code remap = false}
 * mixin classes so Gradle's {@code reobfJar} properly remaps {@code getResource}.
 */
public final class FancyMenuResourceHelper {

    private FancyMenuResourceHelper() {
    }

    public static IResource getAndCloseResource(IResourceManager manager, ResourceLocation location)
            throws IOException {
        try (IResource res = manager.getResource(location)) {
            return res;
        }
    }
}
