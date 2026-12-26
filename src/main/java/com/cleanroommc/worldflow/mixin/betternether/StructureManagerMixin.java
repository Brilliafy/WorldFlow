package com.cleanroommc.worldflow.mixin.betternether;

import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import paulevs.betternether.structures.big.BigStructure;
import paulevs.betternether.structures.big.StructureManager;

import java.util.ArrayList;

/**
 * Fixes BetterNether's {@code StructureManager.placeStructures} bug
 * ({@code !this.toRemove.contains(this.toRemove)}) and replaces {@code O(S * R)}
 * {@code removeAll(toRemove)} with a single {@code O(S)} in-place compaction pass.
 */
@Mixin(value = StructureManager.class, remap = false)
public abstract class StructureManagerMixin {

    @Shadow protected ArrayList<BigStructure> structures;
    @Shadow protected ArrayList<BigStructure> toRemove;

    /**
     * @author WorldFlow
     * @reason Fix contains(this.toRemove) self-check bug and remove completed entries in O(S).
     */
    @Overwrite
    protected void placeStructures(World world, int cx, int cz) {
        ArrayList<BigStructure> list = this.structures;
        int n = list.size();
        if (n == 0) {
            return;
        }
        int write = 0;
        for (int i = 0; i < n; i++) {
            BigStructure s = list.get(i);
            if (s.generationComplete()) {
                continue;
            }
            s.setChunk(world, cx, cz);
            list.set(write++, s);
        }
        if (write < n) {
            list.subList(write, n).clear();
        }
        if (!this.toRemove.isEmpty()) {
            this.toRemove.clear();
        }
    }
}
