package com.cleanroommc.worldflow.mixin;

import net.minecraft.world.gen.structure.StructureComponent;
import net.minecraft.world.gen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;

/**
 * Wraps {@link StructureStart#components} in {@link Collections#synchronizedList(List)} instead of
 * overwriting {@code generateStructure}, preventing ConcurrentModificationException across
 * concurrent workers while remaining compatible with EagleMixins'
 * {@code StructureStartReentrantGenerationMixin} (@WrapOperation on {@code List.iterator()})
 * and UniversalTweaks' {@code UTWitchHutMixin}.
 *
 * <p>{@code new ArrayList<>(components)} calls {@code components.toArray()} atomically on the
 * synchronized wrapper, so snapshot iteration, {@code contains}, {@code remove}, and
 * {@code add} are all thread-safe with strict lock order {@code start -> components}.
 */
@Mixin(StructureStart.class)
public abstract class StructureStartMixin {

    @Shadow
    protected List<StructureComponent> components;

    @Inject(method = "<init>()V", at = @At("RETURN"))
    private void worldflow$syncComponentsDefault(CallbackInfo ci) {
        worldflow$wrapComponents();
    }

    @Inject(method = "<init>(II)V", at = @At("RETURN"))
    private void worldflow$syncComponentsCoords(int chunkX, int chunkZ, CallbackInfo ci) {
        worldflow$wrapComponents();
    }

    @Unique
    private void worldflow$wrapComponents() {
        List<StructureComponent> list = this.components;
        if (list == null) {
            this.components = Collections.synchronizedList(new LinkedList<>());
        } else if (list.getClass() == LinkedList.class || list.getClass() == ArrayList.class) {
            this.components = Collections.synchronizedList(list);
        }
    }
}
