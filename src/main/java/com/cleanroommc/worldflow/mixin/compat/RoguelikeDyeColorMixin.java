package com.cleanroommc.worldflow.mixin.compat;

import com.cleanroommc.worldflow.pipeline.util.StrictModRandom;
import greymerk.roguelike.util.DyeColor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

@Mixin(targets = "greymerk.roguelike.util.DyeColor", remap = false)
public class RoguelikeDyeColorMixin {
    /**
     * @author WorldFlow
     * @reason deterministic strict feature-stage RNG instead of process-global Math.random
     */
    @Overwrite(remap = false)
    public static DyeColor chooseRandom() {
        DyeColor[] v = DyeColor.values();
        return v[(int) (StrictModRandom.nextDouble() * v.length)];
    }
}
