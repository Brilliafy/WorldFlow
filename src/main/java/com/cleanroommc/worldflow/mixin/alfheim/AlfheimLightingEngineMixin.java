package com.cleanroommc.worldflow.mixin.alfheim;

import com.cleanroommc.worldflow.pipeline.IWorldFlowChunk;
import com.cleanroommc.worldflow.pipeline.ProtoChunk;
import com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight;
import com.cleanroommc.worldflow.pipeline.lighting.IAlfheimEngineAccess;
import dev.redstudio.alfheim.lighting.LightingEngine;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import net.minecraft.profiler.Profiler;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Makes Alfheim-1.7's {@link LightingEngine} fully parallel, stencil-aware, leak-free,
 * and resilient to mid-pass exceptions without forking Alfheim's jar:
 * <ul>
 *   <li>Gives each WorldFlow worker an isolated {@link LightingEngine} and private
 *       {@link Profiler} (no shared lock, no ownerThread warning, no profiler race).</li>
 *   <li>Routes {@code getChunk(BlockPos)} to the worker's pre-acquired 3x3 ProtoChunk
 *       stencil instead of {@code chunkProvider.getLoadedChunk}.</li>
 *   <li>Never mutates null or already-published neighbor chunks off-thread; routes those
 *       writes through {@link ThreadLocalWorldView#queueExternalLightDelta}.</li>
 *   <li>Skips synchronous whole-world {@code processLightUpdates()} triggered by
 *       {@code SPacketChunkData.<init>} for already-lit chunks (fixes L4).</li>
 *   <li>Exposes {@link IAlfheimEngineAccess#worldflow$resetState()} so queues and the
 *       {@code updating} flag are always cleared cleanly in {@code finally}.</li>
 * </ul>
 */
@Mixin(value = LightingEngine.class, remap = false)
public abstract class AlfheimLightingEngineMixin implements IAlfheimEngineAccess {

    @Shadow
    @Final
    private World world;

    @Shadow
    @Final
    @Mutable
    private Profiler profiler;

    @Shadow
    @Final
    private Thread ownerThread;

    @Shadow
    private boolean updating;

    @Shadow
    private Chunk currentChunk;

    @Shadow
    private long currentChunkIdentifier;

    @Shadow
    private LongArrayFIFOQueue currentQueue;

    @Shadow
    @Final
    private LongArrayFIFOQueue[] lightUpdateQueues;

    @Shadow
    @Final
    private LongArrayFIFOQueue[] darkeningQueues;

    @Shadow
    @Final
    private LongArrayFIFOQueue[] brighteningQueues;

    @Shadow
    @Final
    private LongArrayFIFOQueue initialBrightenings;

    @Shadow
    @Final
    private LongArrayFIFOQueue initialDarkenings;

    @Unique
    private boolean worldflow$workerOwned;

    @Override
    public void worldflow$markWorkerOwned() {
        if (!this.worldflow$workerOwned) {
            this.profiler = new Profiler();
            this.worldflow$workerOwned = true;
        }
    }

    @Override
    public void worldflow$resetState() {
        this.updating = false;
        this.currentChunk = null;
        this.currentChunkIdentifier = -1L;
        this.currentQueue = null;
        if (this.initialBrightenings != null) {
            AlfheimThreadLocalLight.recordQueueMaxLen(this.initialBrightenings.size());
            this.initialBrightenings.clear();
        }
        if (this.initialDarkenings != null) {
            AlfheimThreadLocalLight.recordQueueMaxLen(this.initialDarkenings.size());
            this.initialDarkenings.clear();
        }
        if (this.lightUpdateQueues != null) {
            for (LongArrayFIFOQueue q : this.lightUpdateQueues) {
                if (q != null) {
                    AlfheimThreadLocalLight.recordQueueMaxLen(q.size());
                    q.clear();
                }
            }
        }
        if (this.darkeningQueues != null) {
            for (LongArrayFIFOQueue q : this.darkeningQueues) {
                if (q != null) {
                    AlfheimThreadLocalLight.recordQueueMaxLen(q.size());
                    q.clear();
                }
            }
        }
        if (this.brighteningQueues != null) {
            for (LongArrayFIFOQueue q : this.brighteningQueues) {
                if (q != null) {
                    AlfheimThreadLocalLight.recordQueueMaxLen(q.size());
                    q.clear();
                }
            }
        }
    }

    @Inject(method = "<init>", at = @At("RETURN"), remap = false)
    private void worldflow$isolateProfiler(World world, CallbackInfo ci) {
        if (ThreadLocalWorldView.isGenerating()) {
            this.profiler = new Profiler();
            this.worldflow$workerOwned = true;
        }
    }

    @Inject(method = "processLightUpdates", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$skipPacketLightFlush(CallbackInfo ci) {
        if (AlfheimThreadLocalLight.consumeSkipPacketLightFlush()) {
            AlfheimThreadLocalLight.LIGHT_PACKET_SKIP_COUNT.incrementAndGet();
            ci.cancel();
        }
    }

    @Inject(method = "scheduleLightUpdate(Lnet/minecraft/world/EnumSkyBlock;Lnet/minecraft/util/math/BlockPos;)V",
            at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$redirectScheduleToWorker(EnumSkyBlock lightType, BlockPos pos, CallbackInfo ci) {
        if (!this.worldflow$workerOwned && ThreadLocalWorldView.isGenerating()) {
            LightingEngine worker = AlfheimThreadLocalLight.getForWorker(this.world);
            if (worker != null && worker != (Object) this) {
                worker.scheduleLightUpdate(lightType, pos);
                ci.cancel();
            }
        }
    }

    @Inject(method = "processLightUpdatesForType",
            at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$redirectProcessToWorker(EnumSkyBlock lightType, CallbackInfo ci) {
        if (!this.worldflow$workerOwned && ThreadLocalWorldView.isGenerating()) {
            LightingEngine worker = AlfheimThreadLocalLight.getForWorker(this.world);
            if (worker != null && worker != (Object) this) {
                worker.processLightUpdatesForType(lightType);
                ci.cancel();
            }
        }
    }

    @Inject(method = "getChunk", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$stencilGetChunk(BlockPos pos, CallbackInfoReturnable<Chunk> cir) {
        if (!ThreadLocalWorldView.isGenerating()) {
            return;
        }
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        ProtoChunk local = ThreadLocalWorldView.getLocalProtoChunk(this.world, cx, cz);
        if (local != null && local.getChunk() != null) {
            cir.setReturnValue(local.getChunk());
            return;
        }
        Chunk published = PublishedChunkMirror.get(this.world, cx, cz);
        cir.setReturnValue(published);
    }

    @Inject(method = "enqueueBrightening", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$guardPublishedBrightening(BlockPos blockPos, long longPos, byte newLight,
                                                     Chunk chunk, EnumSkyBlock lightType, CallbackInfo ci) {
        if (chunk == null) {
            if (blockPos != null && ThreadLocalWorldView.isLightingExternalPos(blockPos)) {
                AlfheimThreadLocalLight.LIGHT_EXT_DELTAS_QUEUED.incrementAndGet();
                ThreadLocalWorldView.queueExternalLightDelta(this.world, blockPos, lightType == EnumSkyBlock.SKY, newLight & 15);
            }
            ci.cancel();
            return;
        }
        if (ThreadLocalWorldView.isLightingNonCenter(chunk)
                || (chunk instanceof IWorldFlowChunk && ((IWorldFlowChunk) chunk).worldflow$isPublished() && ThreadLocalWorldView.isGenerating())) {
            AlfheimThreadLocalLight.LIGHT_EXT_DELTAS_QUEUED.incrementAndGet();
            ThreadLocalWorldView.queueExternalLightDelta(this.world, blockPos, lightType == EnumSkyBlock.SKY, newLight & 15);
            ci.cancel();
        }
    }

    @Inject(method = "enqueueDarkening", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$guardPublishedDarkening(BlockPos blockPos, long longPos, byte oldLight,
                                                   Chunk chunk, EnumSkyBlock lightType, CallbackInfo ci) {
        if (chunk == null) {
            ci.cancel();
            return;
        }
        if (ThreadLocalWorldView.isLightingNonCenter(chunk)
                || (chunk instanceof IWorldFlowChunk && ((IWorldFlowChunk) chunk).worldflow$isPublished() && ThreadLocalWorldView.isGenerating())) {
            AlfheimThreadLocalLight.LIGHT_EXT_DELTAS_QUEUED.incrementAndGet();
            ThreadLocalWorldView.queueExternalLightDelta(this.world, blockPos, lightType == EnumSkyBlock.SKY, 0);
            ci.cancel();
        }
    }

    @Redirect(method = "processLightUpdatesForTypeInner",
              at = @At(value = "INVOKE", target = "Lnet/minecraft/world/World;func_175679_n(Lnet/minecraft/util/math/BlockPos;)V"),
              remap = false, require = 0)
    private void worldflow$skipNotifyLightSetOffThread(World world, BlockPos pos) {
        if (!ThreadLocalWorldView.isGenerating()) {
            world.notifyLightSet(pos);
        }
    }
}
