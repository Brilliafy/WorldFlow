package com.cleanroommc.worldflow.mixin.compat;

import com.cleanroommc.worldflow.pipeline.util.StrictModRandom;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(targets = "com.github.fnar.roguelike.dungeon.rooms.PlatformsRoom", remap = false)
public class RoguelikePlatformsRoomMixin {
    @Redirect(
            method = "chooseRandomBlockPattern",
            at = @At(value = "INVOKE", target = "Ljava/lang/Math;random()D"),
            remap = false)
    private static double worldflow$strictRandom() {
        return StrictModRandom.nextDouble();
    }
}
