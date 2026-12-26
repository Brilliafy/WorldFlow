package com.cleanroommc.worldflow.cascade.staging;

import com.cleanroommc.worldflow.config.ModConfig;
import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import com.cleanroommc.worldflow.pipeline.isolation.WorkerGeneratorContext;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.event.terraingen.PopulateChunkEvent;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

public class ChunkEventHandler {

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onWorldLoad(WorldEvent.Load event) {
        if (event.getWorld().isRemote || !(event.getWorld() instanceof WorldServer)) {
            return;
        }
        WorldServer worldServer = (WorldServer) event.getWorld();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("WORLD_LOAD", "dim", worldServer.provider.getDimension(),
                "seed", worldServer.getSeed(), "worldName", worldServer.getWorldInfo().getWorldName(),
                "saveDir", worldServer.getSaveHandler() != null ? worldServer.getSaveHandler().getWorldDirectory() : "null",
                "provider", worldServer.provider.getClass().getName(),
                "generator", worldServer.getChunkProvider() != null && worldServer.getChunkProvider().chunkGenerator != null
                        ? worldServer.getChunkProvider().chunkGenerator.getClass().getName() : "null",
                "worldType", worldServer.getWorldType() != null ? worldServer.getWorldType().getName() : "null",
                "biomeProvider", worldServer.getBiomeProvider() != null ? worldServer.getBiomeProvider().getClass().getName() : "null",
                "hasSkyLight", worldServer.provider.hasSkyLight(),
                "seaLevel", worldServer.getSeaLevel(), "height", worldServer.getHeight());
        WorkerGeneratorContext.fireInitNoiseGensEvent(worldServer, null);
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onPopulatePre(PopulateChunkEvent.Pre event) {
        if (ModConfig.GENERAL.enableCascadeFix && ModConfig.GENERAL.stageForgeDecorators) {
            GenerationContext.enterPopulate(event.getChunkX(), event.getChunkZ(), "ForgeDecorator");
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onPopulatePost(PopulateChunkEvent.Post event) {
        if (ModConfig.GENERAL.enableCascadeFix && ModConfig.GENERAL.stageForgeDecorators) {
            GenerationContext.exitPopulate();
        }
    }

    /**
     * Staged cross-chunk writes may target a chunk that was published earlier. Flush
     * them during unload, which runs before the chunk is serialised, so a late write is
     * never dropped just because the chunk left the loaded set.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onChunkUnload(ChunkEvent.Unload event) {
        if (event.getWorld().isRemote || !(event.getWorld() instanceof WorldServer)) {
            return;
        }
        WorldServer worldServer = (WorldServer) event.getWorld();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("CHUNK_UNLOAD", "dim", worldServer.provider.getDimension(),
                "x", event.getChunk().x, "z", event.getChunk().z);
        // Apply any deferred cross-chunk light updates before the chunk is serialized.
        com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.applyPendingLightDeltasForChunk(worldServer, event.getChunk());
        CascadeBlockBuffer.INSTANCE.flushBeforeUnload(worldServer, event.getChunk());
        com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.requestLight(worldServer, event.getChunk().x, event.getChunk().z);
        com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror.remove(worldServer, event.getChunk().x, event.getChunk().z);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onChunkLoad(ChunkEvent.Load event) {
        if (event.getWorld().isRemote || !(event.getWorld() instanceof WorldServer)) {
            return;
        }

        WorldServer worldServer = (WorldServer) event.getWorld();
        Chunk chunk = event.getChunk();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("CHUNK_LOAD_EVENT", "dim", worldServer.provider.getDimension(),
                "x", chunk.x, "z", chunk.z, "class", chunk.getClass().getName());
        if (chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) {
            // Every live chunk (vanilla-loaded or pipeline-published) is server-owned;
            // workers must stage writes instead of mutating its palette/TE map.
            ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$setPublished(true);
        }
        com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror.put(worldServer, chunk);
        CascadeBlockBuffer.INSTANCE.flushChunk(worldServer, chunk);
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onWorldSave(WorldEvent.Save event) {
        if (event.getWorld().isRemote || !(event.getWorld() instanceof WorldServer)) {
            return;
        }

        WorldServer worldServer = (WorldServer) event.getWorld();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("WORLD_SAVE_EVENT", "dim", worldServer.provider.getDimension(),
                "stagedBlocks", CascadeBlockBuffer.INSTANCE.getCurrentlyStagedCount(),
                "loadedChunks", worldServer.getChunkProvider().getLoadedChunkCount());
        // WorldServerSaveMixin already quiesced/flushed before saveLevel/saveChunks.
        if (ModConfig.GENERAL.persistStagedBlocks) {
            CascadeSavedData savedData = CascadeSavedData.get(event.getWorld());
            int pruned = savedData.pruneGenerated(worldServer);
            if (pruned > 0) {
                com.cleanroommc.worldflow.WorldFlow.LOGGER.info("[WorldFlow] Pruned {} generated chunk(s) from persisted staging", pruned);
            }
            savedData.markDirty();
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onWorldUnload(WorldEvent.Unload event) {
        if (event.getWorld().isRemote || !(event.getWorld() instanceof WorldServer)) {
            return;
        }

        WorldServer worldServer = (WorldServer) event.getWorld();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("WORLD_UNLOAD", "dim", worldServer.provider.getDimension(),
                "seed", worldServer.getSeed());
        GenerationScheduler.getInstance().quiesceAndDrain(worldServer, 60000L);
        com.cleanroommc.worldflow.pipeline.otg.OTGStructureService.resetPlotted();
        com.cleanroommc.worldflow.pipeline.otg.OTGParallelContext.clearWorld(worldServer);
        com.cleanroommc.worldflow.pipeline.otg.OTGCompatBridge.clearWorld(worldServer);
        com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.clearAll();
        com.cleanroommc.worldflow.pipeline.isolation.WorkerGeneratorContext.clearAll();
        com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror.clear(worldServer);
        com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.clearPendingLightDeltas(worldServer);
        com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.clearWorld(worldServer);
        CascadeBlockBuffer.INSTANCE.clearDimension(worldServer.provider.getDimension());
    }
}
