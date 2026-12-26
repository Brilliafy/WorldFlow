package com.cleanroommc.worldflow.mixin.fancymenu;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;

/**
 * Closes the {@link InputStream} returned by {@code IResource.getInputStream()} after
 * {@code ImageIO.read} in FancyMenu's {@code ResourcePackAnimationRenderer.setupAnimationSize}.
 */
@Mixin(targets = "de.keksuccino.fancymenu.menu.animation.ResourcePackAnimationRenderer", remap = false)
public abstract class FancyMenuResourcePackAnimationMixin {

    @Redirect(
            method = "setupAnimationSize",
            at = @At(
                    value = "INVOKE",
                    target = "Ljavax/imageio/ImageIO;read(Ljava/io/InputStream;)Ljava/awt/image/BufferedImage;"
            ),
            remap = false,
            require = 0
    )
    private BufferedImage worldflow$readAndCloseImage(InputStream in) throws IOException {
        try (InputStream closeable = in) {
            return ImageIO.read(closeable);
        }
    }
}
