package com.cleanroommc.worldflow.mixin.compat;

import com.cleanroommc.worldflow.pipeline.util.StrictModRandom;
import com.github.fnar.minecraft.material.Wood;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

@Mixin(targets = "com.github.fnar.minecraft.material.Wood", remap = false)
public class RoguelikeWoodMixin {
    /**
     * @author WorldFlow
     * @reason deterministic strict feature-stage RNG instead of process-global Math.random
     */
    @Overwrite(remap = false)
    public static Wood chooseRandom() {
        Wood[] v = Wood.values();
        return v[(int) (StrictModRandom.nextDouble() * v.length)];
    }
}
