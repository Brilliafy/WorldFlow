package com.cleanroommc.worldflow.mixin.compat;

import com.cleanroommc.worldflow.pipeline.util.StrictModRandom;
import com.github.fnar.minecraft.item.DesignPattern;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

@Mixin(targets = "com.github.fnar.minecraft.item.DesignPattern", remap = false)
public class RoguelikeDesignPatternMixin {
    /**
     * @author WorldFlow
     * @reason deterministic strict feature-stage RNG instead of process-global Math.random
     */
    @Overwrite(remap = false)
    public static DesignPattern chooseRandom() {
        DesignPattern[] v = DesignPattern.values();
        return v[(int) (StrictModRandom.nextDouble() * v.length)];
    }
}
