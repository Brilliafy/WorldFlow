package com.cleanroommc.worldflow.mixin;

import net.minecraft.world.World;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import net.minecraft.world.gen.structure.StructureComponent;
import net.minecraft.world.gen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * Prevents ConcurrentModificationException on {@link StructureStart#components} (a LinkedList)
 * when overlapping structure generation / NBT serialization access the same StructureStart.
 * Intentionally does NOT touch {@code writeStructureComponentsToNBT} to remain compatible with
 * UniversalTweaks' UTWitchHutMixin.
 */
@Mixin(StructureStart.class)
public abstract class StructureStartMixin {

    @Shadow
    protected List<StructureComponent> components;

    /**
     * @author WorldFlow
     * @reason Synchronize LinkedList iteration and iterator.remove() across concurrent workers.
     */
    @Overwrite
    public void generateStructure(World worldIn, Random rand, StructureBoundingBox structurebb) {
        synchronized (this) {
            Iterator<StructureComponent> iterator = this.components.iterator();
            while (iterator.hasNext()) {
                StructureComponent structurecomponent = iterator.next();
                if (structurecomponent.getBoundingBox().intersectsWith(structurebb)
                        && !structurecomponent.addComponentParts(worldIn, rand, structurebb)) {
                    iterator.remove();
                }
            }
        }
    }
}
