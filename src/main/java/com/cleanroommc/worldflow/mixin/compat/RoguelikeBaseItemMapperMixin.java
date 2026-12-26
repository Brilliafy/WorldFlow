package com.cleanroommc.worldflow.mixin.compat;

import com.github.fnar.minecraft.item.mapper.BaseItemMapper1_12;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Random;

/**
 * Replaces RoguelikeDungeons' shared static {@code BaseItemMapper1_12.RAND} with a
 * {@link ThreadLocal} {@link Random} so parallel dungeon loot generation is race-free.
 */
@Mixin(value = BaseItemMapper1_12.class, remap = false)
public abstract class RoguelikeBaseItemMapperMixin {

    @Unique
    private static final ThreadLocal<Random> WORLDFLOW_MAPPER_RAND =
            ThreadLocal.withInitial(() -> new Random(0L));

    @Redirect(
            method = "*",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/github/fnar/minecraft/item/mapper/BaseItemMapper1_12;RAND:Ljava/util/Random;",
                    opcode = Opcodes.GETSTATIC
            ),
            remap = false,
            require = 0
    )
    private static Random worldflow$threadLocalRand() {
        return WORLDFLOW_MAPPER_RAND.get();
    }
}
