package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.config.ModConfig;
import com.cleanroommc.worldflow.pipeline.ChunkStatus;
import com.cleanroommc.worldflow.pipeline.GenerationPriority;
import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import com.cleanroommc.worldflow.pipeline.IPlayerChunkMapEntry;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.server.management.PlayerChunkMap;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkWatchEvent;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

@Mixin(PlayerChunkMapEntry.class)
public abstract class PlayerChunkMapEntryMixin implements IPlayerChunkMapEntry {

    @Shadow
    @Final
    private PlayerChunkMap playerChunkMap;

    @Shadow
    @Final
    private ChunkPos pos;

    @Shadow
    private Chunk chunk;

    @Shadow
    @Final
    private List<EntityPlayerMP> players;

    @Shadow
    private int changes;

    @Shadow
    private int changedSectionFilter;

    @Shadow
    private boolean sentToPlayers;

    @Override
    public void worldflow$setChunk(Chunk chunk) {
        this.chunk = chunk;
    }

    @Override
    public boolean worldflow$sendPreEncoded(SPacketChunkData packet) {
        if (this.sentToPlayers) {
            return true;
        }
        if (this.chunk == null || !this.chunk.isTerrainPopulated() || !this.chunk.isLightPopulated() || packet == null) {
            return false;
        }
        if (this.players.isEmpty()) {
            return false;
        }
        this.changes = 0;
        this.changedSectionFilter = 0;
        this.sentToPlayers = true;
        WorldServer world = this.playerChunkMap.getWorldServer();
        for (EntityPlayerMP player : this.players) {
            player.connection.sendPacket(packet);
            world.getEntityTracker().sendLeashedEntitiesInChunk(player, this.chunk);
            MinecraftForge.EVENT_BUS.post(new ChunkWatchEvent.Watch(this.chunk, player));
        }
        return true;
    }

    @Override
    public boolean worldflow$sendLightUpdate(int dirtySectionMask) {
        if (!this.sentToPlayers || this.chunk == null || this.players.isEmpty() || dirtySectionMask == 0) {
            return false;
        }
        int mask = dirtySectionMask & 0xFFFF;
        if (mask == 0) {
            return false;
        }
        com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.setSkipPacketLightFlush(true);
        try {
            SPacketChunkData packet = new SPacketChunkData(this.chunk, mask);
            for (EntityPlayerMP player : this.players) {
                player.connection.sendPacket(packet);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.setSkipPacketLightFlush(false);
        }
    }

    @org.spongepowered.asm.mixin.Unique
    private static final long WORLDFLOW$DISK_LOAD_BUDGET_NANOS = 8_000_000L;
    @org.spongepowered.asm.mixin.Unique
    private static int worldflow$diskLoadTick = Integer.MIN_VALUE;
    @org.spongepowered.asm.mixin.Unique
    private static long worldflow$diskLoadSpentNanos = 0L;

    @Inject(method = "providePlayerChunk(Z)Z", at = @At("HEAD"), cancellable = true)
    private void worldflow$onProvidePlayerChunk(boolean canGenerate, CallbackInfoReturnable<Boolean> cir) {
        if (!ModConfig.CONCURRENCY.enableParallelGeneration) {
            return;
        }

        if (this.chunk != null) {
            cir.setReturnValue(true);
            return;
        }

        WorldServer world = this.playerChunkMap.getWorldServer();

        // 1. If chunk is already loaded in ChunkProviderServer, capture it immediately
        Chunk loaded = world.getChunkProvider().getLoadedChunk(this.pos.x, this.pos.z);
        if (loaded != null) {
            this.chunk = loaded;
            cir.setReturnValue(true);
            return;
        }

        // 2. Pipeline fast-path BEFORE disk-existence check: providePlayerChunk fires for all
        // ~360 player chunks every tick. Checking inFlight/pending first eliminates ~98% of
        // isChunkGeneratedAt() checks (207k+ calls) for chunks already confirmed absent from disk.
        int dim = world.provider != null ? world.provider.getDimension() : 0;
        long key = ChunkPos.asLong(this.pos.x, this.pos.z);
        GenerationScheduler scheduler = GenerationScheduler.getInstance();
        if (scheduler.getInFlight(dim, key) != null || scheduler.getPendingRequest(dim, key) != null) {
            cir.setReturnValue(false);
            return;
        }

        // 3. DISK-EXISTENCE GUARD: If saved on disk, load from disk — NEVER pipeline generate!
        if (world.getChunkProvider().chunkLoader != null) {
            int tick = world.getMinecraftServer() != null ? world.getMinecraftServer().getTickCounter() : 0;
            if (tick != worldflow$diskLoadTick) {
                worldflow$diskLoadTick = tick;
                worldflow$diskLoadSpentNanos = 0L;
            }
            if (worldflow$diskLoadSpentNanos >= WORLDFLOW$DISK_LOAD_BUDGET_NANOS) {
                cir.setReturnValue(false);
                return;
            }
            long diskCheckStart = System.nanoTime();
            boolean onDisk = world.getChunkProvider().chunkLoader.isChunkGeneratedAt(this.pos.x, this.pos.z);
            long diskCheckDur = System.nanoTime() - diskCheckStart;
            com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.recordDiskExistenceCheck(diskCheckDur);
            if (onDisk) {
                long loadStart = System.nanoTime();
                Chunk diskChunk = world.getChunkProvider().loadChunk(this.pos.x, this.pos.z);
                worldflow$diskLoadSpentNanos += (System.nanoTime() - loadStart);
                if (diskChunk != null) {
                    this.chunk = diskChunk;
                    cir.setReturnValue(true);
                    return;
                }
                // If queued for async load (ChunkFlow), keep entry pending without generating
                cir.setReturnValue(false);
                return;
            }
        }

        if (!canGenerate) {
            cir.setReturnValue(false);
            return;
        }

        // Trigger initial radial spawn burst once per ungenerated dimension before scheduling this entry.
        com.cleanroommc.worldflow.pipeline.SpawnBurstCoordinator.tryStartForNearestPlayer(world, this.pos.x, this.pos.z);

        // Request asynchronous generation from the staged pipeline with PLAYER priority
        scheduler.requestChunk(
                world,
                this.pos.x,
                this.pos.z,
                ChunkStatus.FULL,
                GenerationPriority.PLAYER
        );

        // 3. Check again if it was published concurrently
        loaded = world.getChunkProvider().getLoadedChunk(this.pos.x, this.pos.z);
        if (loaded != null) {
            this.chunk = loaded;
            cir.setReturnValue(true);
            return;
        }

        // 4. Leave chunk null and return false: entry remains pending without blocking server tick
        cir.setReturnValue(false);
    }
}
