package com.cleanroommc.worldflow.mixin.doomlike;

import jaredbgreat.dldungeons.builder.BlockFamily;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Random;

/**
 * Replaces DoomlikeDungeons' shared static {@code BlockFamily.random} with a
 * {@link ThreadLocal} {@link Random} so parallel dungeon builders never contend or race.
 */
@Mixin(value = BlockFamily.class, remap = false)
public abstract class DoomlikeBlockFamilyMixin {

    @Unique
    private static final ThreadLocal<Random> WORLDFLOW_FAMILY_RAND = ThreadLocal.withInitial(Random::new);

    /**
     * @author WorldFlow
     * @reason Seed only the calling thread's Random instead of mutating a global static field.
     */
    @Overwrite(remap = false)
    public static void setRadnom(Random r) {
        if (r != null) {
            WORLDFLOW_FAMILY_RAND.set(r);
        }
    }

    @Redirect(
            method = "*",
            at = @At(
                    value = "FIELD",
                    target = "Ljaredbgreat/dldungeons/builder/BlockFamily;random:Ljava/util/Random;",
                    opcode = Opcodes.GETSTATIC
            ),
            remap = false,
            require = 0
    )
    private static Random worldflow$getThreadLocalRandom() {
        return WORLDFLOW_FAMILY_RAND.get();
    }
}
