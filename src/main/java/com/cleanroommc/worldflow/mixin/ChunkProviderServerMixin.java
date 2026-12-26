package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;
import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import com.cleanroommc.worldflow.pipeline.PublishManager;
import com.cleanroommc.worldflow.pipeline.StatusHolder;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.annotation.Nullable;
import java.util.concurrent.TimeUnit;

@Mixin(ChunkProviderServer.class)
public abstract class ChunkProviderServerMixin {

    @Shadow
    @Final
    public WorldServer world;

    @Shadow
    public net.minecraft.world.chunk.storage.IChunkLoader chunkLoader;

    @Shadow
    @Nullable
    public abstract Chunk getLoadedChunk(int x, int z);

    @Shadow
    @Nullable
    public abstract Chunk loadChunk(int x, int z);

    private static boolean worldflow$isPublished(Chunk chunk) {
        return chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$isPublished();
    }

    @Inject(method = "getLoadedChunk(II)Lnet/minecraft/world/chunk/Chunk;",
            at = @At("HEAD"),
            cancellable = true)
    private void worldflow$onGetLoadedChunk(int x, int z, CallbackInfoReturnable<Chunk> cir) {
        if (!ModConfig.CONCURRENCY.enableParallelGeneration) {
            return;
        }
        // Off-thread generation workers must see their 3x3 ProtoChunk stencil, retained
        // proto chunks, and PublishedChunkMirror — never null (which makes DynamicTrees
        // SafeChunkBounds mark all tiles INVALID and strip every tree's leaves, and makes
        // third-party structure mods abort spawning). Returns null when truly absent.
        if (com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.isGenerating()) {
            cir.setReturnValue(com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getRealChunkOrNull(this.world, x, z));
        }
    }

    @Inject(method = "provideChunk(II)Lnet/minecraft/world/chunk/Chunk;",
            at = @At("HEAD"),
            cancellable = true)
    private void worldflow$onProvideChunk(int x, int z, CallbackInfoReturnable<Chunk> cir) {
        if (!ModConfig.CONCURRENCY.enableParallelGeneration) {
            return;
        }

        // 0. Off-thread worker guard: never trigger vanilla chunk generation/population.
        if (com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.isGenerating()) {
            Chunk chunk = com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getChunk(this.world, x, z);
            if (chunk != null) {
                cir.setReturnValue(chunk);
                return;
            }
        }

        // 1. ChunkProviderServer mutates loadedChunks/loadingChunks/entities; only the
        // server thread may call the vanilla path. Never let rogue off-thread callers
        // (e.g. vanilla BlockBeacon$1 on HttpUtil's Downloader pool) fall through into
        // vanilla provideChunk -> Chunk.populate -> live world/entity mutation!
        if (!this.world.isCallingFromMinecraftThread()) {
            Chunk loaded = this.getLoadedChunk(x, z);
            if (loaded != null) {
                cir.setReturnValue(loaded);
                return;
            }
            Chunk mirrored = com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror.get(this.world, x, z);
            if (mirrored != null) {
                cir.setReturnValue(mirrored);
                return;
            }
            cir.setReturnValue(new net.minecraft.world.chunk.EmptyChunk(this.world, x, z));
            return;
        }

        // 2. Already in RAM
        Chunk loaded = this.getLoadedChunk(x, z);
        if (loaded != null) {
            cir.setReturnValue(loaded);
            return;
        }

        // 3. Saved on disk: load complete chunk on this thread; never pipeline-generate it.
        if (this.chunkLoader != null && this.chunkLoader.isChunkGeneratedAt(x, z)) {
            Chunk diskChunk = this.loadChunk(x, z);
            if (diskChunk != null) {
                cir.setReturnValue(diskChunk);
                return;
            }
        }

        int dim = this.world.provider != null ? this.world.provider.getDimension() : 0;
        long key = ChunkPos.asLong(x, z);
        StatusHolder holder = GenerationScheduler.getInstance().getInFlight(dim, key);
        if (holder == null) {
            holder = GenerationScheduler.getInstance().getPendingRequest(dim, key);
        }

        if (holder == null) {
            // No pipeline request exists: do NOT start one here and do NOT return a
            // half-built ProtoChunk. Let vanilla provideChunk generate fully on the
            // main thread. Parallel path is for async/pre-generation requests.
            return;
        }

        if (holder.isDone()) {
            Chunk published = this.getLoadedChunk(x, z);
            if (published != null && worldflow$isPublished(published)) {
                cir.setReturnValue(published);
                return;
            }
        }

        if (holder.isWorkerDone() || holder.getCurrentStatus().isAtLeast(com.cleanroommc.worldflow.pipeline.ChunkStatus.LIGHT)) {
            PublishManager.INSTANCE.publishChunk(this.world, holder);
            Chunk published = this.getLoadedChunk(x, z);
            if (published != null && worldflow$isPublished(published)) {
                cir.setReturnValue(published);
                return;
            }
        }

        // Fast-join at FEATURES_DONE: all blocks are already finalized, so finish LIGHT
        // inline (~5 ms) and publish instead of throwing away all BASE+FEATURES work!
        if (holder.isFeaturesDone() && !holder.isLightRunning() && !holder.isAbandoned()) {
            try {
                com.cleanroommc.worldflow.pipeline.ProtoChunk proto = holder.getProtoChunk();
                if (proto != null && proto.getChunk() != null) {
                    try {
                        proto.flushStagedBlocksBefore(this.world, Long.MAX_VALUE);
                    } catch (Throwable ignored) {
                    }
                    if (!proto.getChunk().isLightPopulated()) {
                        proto.getChunk().checkLight();
                    }
                    holder.cancelRegionLockRequest();
                    holder.releaseRegionLockToken();
                    holder.setCurrentStatus(com.cleanroommc.worldflow.pipeline.ChunkStatus.LIGHT);
                    holder.getWorkerDoneFuture().complete(proto.getChunk());
                    PublishManager.INSTANCE.publishChunk(this.world, holder);
                    Chunk published = this.getLoadedChunk(x, z);
                    if (published != null && worldflow$isPublished(published)) {
                        cir.setReturnValue(published);
                        return;
                    }
                }
            } catch (Throwable fastJoinErr) {
                WorldFlow.LOGGER.debug("[WorldFlow] FEATURES_DONE fast-join failed for [{}, {}]", x, z, fastJoinErr);
            }
        }

        // Never block the server tick thread waiting for a worker: a worker retry
        // may need a scheduled server task, which would deadlock until timeout.
        // Abandon the pipeline request and let vanilla load/generate synchronously;
        // any later worker publish is dropped because a live chunk now exists.
        holder.bumpPriority(com.cleanroommc.worldflow.pipeline.GenerationPriority.IMMEDIATE);
        GenerationScheduler.getInstance().abandonForVanilla(dim, key, holder);
        WorldFlow.LOGGER.warn("[WorldFlow] provideChunk superseded in-flight pipeline chunk [{}, {}] with vanilla path (caller={})",
                x, z, worldflow$summarizeCaller());
    }

    private static String worldflow$summarizeCaller() {
        StackTraceElement[] st = Thread.currentThread().getStackTrace();
        for (int i = 2; i < st.length; i++) {
            String cn = st[i].getClassName();
            if (cn.startsWith("com.cleanroommc.worldflow.")
                    || cn.equals("net.minecraft.world.gen.ChunkProviderServer")
                    || cn.equals("net.minecraft.world.World")
                    || cn.startsWith("java.lang.Thread")) {
                continue;
            }
            return cn + "." + st[i].getMethodName() + ":" + st[i].getLineNumber();
        }
        return "unknown";
    }

    @Inject(method = "provideChunk(II)Lnet/minecraft/world/chunk/Chunk;", at = @At("RETURN"))
    private void worldflow$afterProvideChunk(int x, int z, CallbackInfoReturnable<Chunk> cir) {
        Chunk chunk = cir.getReturnValue();
        if (chunk != null) {
            int dim = this.world.provider != null ? this.world.provider.getDimension() : 0;
            long key = ChunkPos.asLong(x, z);
            StatusHolder holder = GenerationScheduler.getInstance().getInFlight(dim, key);
            if (holder != null && !holder.isDone()
                    && worldflow$isPublished(chunk)) {
                holder.getProtoChunk().setUnderlyingChunk(chunk);
                holder.getProtoChunk().setTerrainPopulated(true);
                holder.setCurrentStatus(com.cleanroommc.worldflow.pipeline.ChunkStatus.FULL);
                holder.setOwnDecorationDone(true);
                holder.getCarversFuture().complete(chunk);
                holder.getWorkerDoneFuture().complete(chunk);
                holder.getFuture().complete(chunk);
                GenerationScheduler.getInstance().removeInFlight(dim, key);
                GenerationScheduler.getInstance().notifyNeighboursOfCompletion(this.world, x, z);
            }
            if (chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) {
                com.cleanroommc.worldflow.pipeline.IWorldFlowChunk wfChunk = (com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk;
                if (wfChunk.worldflow$getGenPath() == com.cleanroommc.worldflow.pipeline.IWorldFlowChunk.GenPath.UNKNOWN) {
                    wfChunk.worldflow$setGenPath(com.cleanroommc.worldflow.pipeline.IWorldFlowChunk.GenPath.INLINE);
                    GenerationScheduler.getInstance().totalChunksInline.incrementAndGet();
                }
            }
            // Any vanilla/inline chunk returned without terrain or light populated will never be
            // sent by PlayerChunkMapEntry.sendToPlayers() and would poison Actinium's ChunkTracker(1)
            // into hiding a 3x3 hole around it. Queue for deferred self-heal once its 3x3 loads.
            if (this.world.isCallingFromMinecraftThread()
                    && !chunk.isEmpty()
                    && (!chunk.isTerrainPopulated() || !chunk.isLightPopulated())) {
                PublishManager.INSTANCE.enqueueSelfHeal(this.world, x, z);
            }
        }
    }
}
