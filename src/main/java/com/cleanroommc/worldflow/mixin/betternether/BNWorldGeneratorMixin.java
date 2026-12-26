package com.cleanroommc.worldflow.mixin.betternether;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.lang.reflect.Method;
import java.util.Random;

/**
 * Guards BetterNether's {@code EventsHandler.onPopulate} against unloaded-area cascades on
 * non-worker paths. The former global {@code worldflow$bnLock} has been replaced by
 * thread-local scratch isolation in {@link BNWorldGeneratorParallelMixin}, allowing all
 * Nether workers to run in parallel.
 */
@Mixin(targets = "paulevs.betternether.events.EventsHandler", remap = false)
public abstract class BNWorldGeneratorMixin {

    @Unique
    private static volatile Method worldflow$generateMethod;
    @Unique
    private static volatile boolean worldflow$generateResolved;

    @Unique
    private static Method worldflow$resolveGenerate() {
        if (worldflow$generateResolved) {
            return worldflow$generateMethod;
        }
        synchronized (BNWorldGeneratorMixin.class) {
            if (worldflow$generateResolved) {
                return worldflow$generateMethod;
            }
            try {
                Class<?> cls = Class.forName("paulevs.betternether.world.BNWorldGenerator");
                worldflow$generateMethod = cls.getMethod("generate", World.class, int.class, int.class, Random.class);
            } catch (Throwable ignored) {
                worldflow$generateMethod = null;
            }
            worldflow$generateResolved = true;
            return worldflow$generateMethod;
        }
    }

    @Redirect(
            method = "onPopulate",
            at = @At(value = "INVOKE",
                    target = "Lpaulevs/betternether/world/BNWorldGenerator;generate(Lnet/minecraft/world/World;IILjava/util/Random;)V"),
            remap = false)
    private void worldflow$safeGenerate(World world, int cx, int cz, Random random) {
        if (world == null || world.isRemote) {
            return;
        }
        if (!ThreadLocalWorldView.isGenerating()) {
            BlockPos center = new BlockPos((cx << 4) + 8, 64, (cz << 4) + 8);
            if (!world.isAreaLoaded(center, 16)) {
                return;
            }
        }
        Method m = worldflow$resolveGenerate();
        if (m == null) {
            return;
        }
        try {
            m.invoke(null, world, cx, cz, random);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new RuntimeException(cause != null ? cause : ite);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }
}
