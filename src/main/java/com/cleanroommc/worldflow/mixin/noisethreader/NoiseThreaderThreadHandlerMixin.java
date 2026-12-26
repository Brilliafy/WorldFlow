package com.cleanroommc.worldflow.mixin.noisethreader;

import noisethreader.handlers.ThreadHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Neutralizes NoiseThreader's intra-chunk octave splitting pool size so WorldFlow's
 * chunk-level parallelism owns all CPU cores with zero nested ForkJoinPool oversubscription.
 */
@Mixin(value = ThreadHandler.class, remap = false)
public abstract class NoiseThreaderThreadHandlerMixin {

    /**
     * @author WorldFlow
     * @reason Avoid nested ForkJoinPool.commonPool() contention inside parallel chunk generation.
     */
    @Overwrite(remap = false)
    public static int getPoolSize() {
        return 0;
    }
}
