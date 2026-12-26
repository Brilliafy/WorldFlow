package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import net.minecraft.util.IProgressUpdate;
import net.minecraft.world.WorldServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Holds the world-generation quiesce window for the whole save. MC 1.12.2 saves
 * in {@code WorldServer.saveAllChunks(boolean, IProgressUpdate)} and fires
 * {@code WorldEvent.Save} only AFTER saveLevel + chunkProviderserver.saveChunks.
 * Hooking saveAllChunks HEAD/RETURN is the only way to stop workers before
 * MapStorage/OTG caches and chunk NBT are serialized.
 */
@Mixin(WorldServer.class)
public abstract class WorldServerSaveMixin {

    @Inject(method = "saveAllChunks", at = @At("HEAD"))
    private void worldflow$beforeSaveAll(boolean silent, IProgressUpdate progress, CallbackInfo ci) {
        WorldServer world = (WorldServer) (Object) this;
        GenerationScheduler.getInstance().beginSaveWindow(120_000L);
        GenerationScheduler.getInstance().quiesceAndDrain(world, 60_000L);
    }

    @Inject(method = "saveAllChunks", at = @At("RETURN"))
    private void worldflow$afterSaveAll(boolean silent, IProgressUpdate progress, CallbackInfo ci) {
        GenerationScheduler.getInstance().endSaveWindow();
        GenerationScheduler.getInstance().endQuiesce();
    }

    @Inject(method = "flushToDisk", at = @At("HEAD"))
    private void worldflow$beforeFlushToDisk(CallbackInfo ci) {
        WorldServer world = (WorldServer) (Object) this;
        GenerationScheduler.getInstance().beginSaveWindow(120_000L);
        GenerationScheduler.getInstance().quiesceAndDrain(world, 60_000L);
    }

    @Inject(method = "flushToDisk", at = @At("RETURN"))
    private void worldflow$afterFlushToDisk(CallbackInfo ci) {
        GenerationScheduler.getInstance().endSaveWindow();
        GenerationScheduler.getInstance().endQuiesce();
    }
}
