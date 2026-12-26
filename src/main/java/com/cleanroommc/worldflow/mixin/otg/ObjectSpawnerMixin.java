package com.cleanroommc.worldflow.mixin.otg;

import com.pg85.otg.configuration.biome.BiomeConfig;
import com.pg85.otg.common.LocalBiome;
import com.pg85.otg.common.LocalWorld;
import com.pg85.otg.generator.ObjectSpawner;
import com.pg85.otg.util.ChunkCoordinate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Random;

/** Profiling hooks only; OTG-Flow owns ObjectSpawner/structure thread-safety. */
@Mixin(value = ObjectSpawner.class, remap = false)
public abstract class ObjectSpawnerMixin {

    @Redirect(
            method = "doPopulate",
            at = @At(value = "INVOKE",
                    target = "Lcom/pg85/otg/common/LocalWorld;placeDefaultStructures(Ljava/util/Random;Lcom/pg85/otg/util/ChunkCoordinate;)Z"),
            remap = false)
    private boolean worldflow$placeDefaultStructures(LocalWorld world, Random rand, ChunkCoordinate chunkCoord) {
        start(3);
        try {
            return world.placeDefaultStructures(rand, chunkCoord);
        } finally {
            end(3);
        }
    }

    private static void start(int i) { com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.start(i); }

    private static void end(int i) { com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.end(i); }

    @Inject(method = "doPopulate", at = @At("HEAD"), remap = false)
    private void wf$doPopHead(ChunkCoordinate c, CallbackInfo ci) {
        com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.resetLastChunk();
        start(4);
    }

    @Inject(method = "doPopulate", at = @At("RETURN"), remap = false)
    private void wf$doPopRet(ChunkCoordinate c, CallbackInfo ci) {
        end(4);
        long tot = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.lastNanos(4);
        if (tot >= 200_000_000L && com.cleanroommc.worldflow.debug.WorldFlowTrace.isEnabled()) {
            long r0 = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.lastNanos(0);
            long b1 = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.lastNanos(1);
            long r2 = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.lastNanos(2);
            long s3 = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.lastNanos(3);
            long p5 = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.lastNanos(5);
            long e6 = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.lastNanos(6);
            long other = Math.max(0L, tot - r0 - b1 - r2 - s3 - p5 - e6);
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("OTG_SLOW",
                    "x", c.getChunkX(), "z", c.getChunkZ(),
                    "totMs", String.format(java.util.Locale.ROOT, "%.1f", tot / 1_000_000.0),
                    "beforeBo4Ms", String.format(java.util.Locale.ROOT, "%.1f", r0 / 1_000_000.0),
                    "bo4Ms", String.format(java.util.Locale.ROOT, "%.1f", b1 / 1_000_000.0),
                    "afterBo4Ms", String.format(java.util.Locale.ROOT, "%.1f", r2 / 1_000_000.0),
                    "defStructMs", String.format(java.util.Locale.ROOT, "%.1f", s3 / 1_000_000.0),
                    "plotBo4Ms", String.format(java.util.Locale.ROOT, "%.1f", p5 / 1_000_000.0),
                    "popEvMs", String.format(java.util.Locale.ROOT, "%.1f", e6 / 1_000_000.0),
                    "otherMs", String.format(java.util.Locale.ROOT, "%.1f", other / 1_000_000.0));
        }
    }

    @Inject(method = "plotBo4Deterministic", at = @At("HEAD"), remap = false)
    private void wf$plotBo4Head(ChunkCoordinate c, CallbackInfo ci) { start(5); }

    @Inject(method = "plotBo4Deterministic", at = @At("RETURN"), remap = false)
    private void wf$plotBo4Ret(ChunkCoordinate c, CallbackInfo ci) { end(5); }

    @Redirect(
            method = "doPopulate",
            at = @At(value = "INVOKE",
                    target = "Lcom/pg85/otg/OTG;firePopulationStartEvent(Lcom/pg85/otg/common/LocalWorld;Ljava/util/Random;ZLcom/pg85/otg/util/ChunkCoordinate;)V"),
            remap = false)
    private void wf$popStartEv(LocalWorld w, Random r, boolean v, ChunkCoordinate c) {
        start(6);
        try { com.pg85.otg.OTG.firePopulationStartEvent(w, r, v, c); } finally { end(6); }
    }

    @Redirect(
            method = "doPopulate",
            at = @At(value = "INVOKE",
                    target = "Lcom/pg85/otg/OTG;firePopulationEndEvent(Lcom/pg85/otg/common/LocalWorld;Ljava/util/Random;ZLcom/pg85/otg/util/ChunkCoordinate;)V"),
            remap = false)
    private void wf$popEndEv(LocalWorld w, Random r, boolean v, ChunkCoordinate c) {
        start(6);
        try { com.pg85.otg.OTG.firePopulationEndEvent(w, r, v, c); } finally { end(6); }
    }

    @Inject(method = "processResourcesBeforeBo4s", at = @At("HEAD"), remap = false)
    private void wf$beforeHead(ChunkCoordinate c, LocalBiome b, BiomeConfig cfg, CallbackInfo ci) { start(0); }

    @Inject(method = "processResourcesBeforeBo4s", at = @At("RETURN"), remap = false)
    private void wf$beforeRet(ChunkCoordinate c, LocalBiome b, BiomeConfig cfg, CallbackInfo ci) { end(0); }

    @Inject(method = "spawnBO4s", at = @At("HEAD"), remap = false)
    private void wf$bo4Head(ChunkCoordinate c, ChunkCoordinate p, CallbackInfo ci) { start(1); }

    @Inject(method = "spawnBO4s", at = @At("RETURN"), remap = false)
    private void wf$bo4Ret(ChunkCoordinate c, ChunkCoordinate p, CallbackInfo ci) { end(1); }

    @Inject(method = "processResourcesAfterBo4s", at = @At("HEAD"), remap = false)
    private void wf$afterHead(ChunkCoordinate c, boolean v, LocalBiome b, BiomeConfig cfg, CallbackInfo ci) { start(2); }

    @Inject(method = "processResourcesAfterBo4s", at = @At("RETURN"), remap = false)
    private void wf$afterRet(ChunkCoordinate c, boolean v, LocalBiome b, BiomeConfig cfg, CallbackInfo ci) { end(2); }

    @Redirect(
            method = "processResourcesBeforeBo4s",
            at = @At(value = "INVOKE",
                    target = "Lcom/pg85/otg/generator/resource/Resource;process(Lcom/pg85/otg/common/LocalWorld;Ljava/util/Random;ZLcom/pg85/otg/util/ChunkCoordinate;)V"),
            remap = false)
    private void wf$timeResBefore(com.pg85.otg.generator.resource.Resource res, LocalWorld w, Random r, boolean v, ChunkCoordinate c) {
        long t0 = System.nanoTime();
        try {
            res.process(w, r, v, c);
        } finally {
            com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.recordResource(res.getClass().getSimpleName(), System.nanoTime() - t0);
        }
    }

    @Redirect(
            method = "processResourcesAfterBo4s",
            at = @At(value = "INVOKE",
                    target = "Lcom/pg85/otg/generator/resource/Resource;process(Lcom/pg85/otg/common/LocalWorld;Ljava/util/Random;ZLcom/pg85/otg/util/ChunkCoordinate;)V"),
            remap = false)
    private void wf$timeResAfter(com.pg85.otg.generator.resource.Resource res, LocalWorld w, Random r, boolean v, ChunkCoordinate c) {
        long t0 = System.nanoTime();
        try {
            res.process(w, r, v, c);
        } finally {
            com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.recordResource(res.getClass().getSimpleName(), System.nanoTime() - t0);
        }
    }
}
