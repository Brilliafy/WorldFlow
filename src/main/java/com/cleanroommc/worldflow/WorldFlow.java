package com.cleanroommc.worldflow;

import com.cleanroommc.worldflow.cascade.staging.ChunkEventHandler;
import com.cleanroommc.worldflow.command.CommandWorldFlow;
import com.cleanroommc.worldflow.pregen.PregeneratorEngine;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod(
        modid = WorldFlow.MOD_ID,
        name = WorldFlow.MOD_NAME,
        version = WorldFlow.VERSION,
        acceptableRemoteVersions = "*",
        dependencies = "required-after:openterraingenerator;required-after:chunkflow"
)
public class WorldFlow {

    public static final String MOD_ID = "worldflow";
    public static final String MOD_NAME = "World Flow";
    public static final String VERSION = "1.0.3";

    public static final Logger LOGGER = LogManager.getLogger(MOD_NAME);

    @Mod.Instance(MOD_ID)
    public static WorldFlow instance;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        // Hard requirement: OTG-Flow MUST be installed; stock OTG 9.7 is not supported.
        boolean flowOk = false;
        try {
            Class<?> marker = Class.forName("com.pg85.otg.OTGFlow", false, WorldFlow.class.getClassLoader());
            Object res = marker.getMethod("isFlowEdition").invoke(null);
            flowOk = Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            flowOk = false;
        }
        if (!flowOk) {
            String msg = "[WorldFlow] FATAL: OTG-Flow (Flow Edition) is REQUIRED. Stock OpenTerrainGenerator 9.7 is NOT supported. Remove stock OTG and install OTG-Flow-1.12.2-v9.7.1V.jar (or newer).";
            LOGGER.fatal(msg);
            throw new IllegalStateException(msg);
        }
        com.cleanroommc.worldflow.compat.NoiseThreaderGuard.apply();
        try {
            java.io.File gameDir = event.getModConfigurationDirectory() != null
                    ? event.getModConfigurationDirectory().getParentFile() : null;
            com.cleanroommc.worldflow.debug.WorldFlowTrace.init(gameDir);
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MOD_PREINIT", "wfVersion", VERSION, "gameDir", gameDir);
        } catch (Throwable t) {
            LOGGER.warn("[WorldFlowTrace] init failed in preInit", t);
        }
        LOGGER.info("World Flow initialized with OTG-Flow (DETERMINISTIC_PARALLEL pipeline).");
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        MinecraftForge.EVENT_BUS.register(new PregeneratorEngine());
        MinecraftForge.EVENT_BUS.register(new com.cleanroommc.worldflow.pipeline.TileEntityHygieneHandler());
        MinecraftForge.EVENT_BUS.register(ChunkEventHandler.class);
        if (com.cleanroommc.worldflow.config.ModConfig.CONCURRENCY != null && com.cleanroommc.worldflow.config.ModConfig.CONCURRENCY.enableParallelGeneration) {
            com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.getInstance().init();
            LOGGER.info("[WorldFlow] True parallel staged generation pipeline ACTIVE ({} worker threads).",
                    com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.effectiveThreads());
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("WORKER_POOL_INIT",
                "effectiveThreads", com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.effectiveThreads(),
                "maxTotalWorkers", com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.getMaxTotalWorkers());
        } else {
            LOGGER.info("[WorldFlow] True parallel staged generation pipeline DISABLED (vanilla inline synchronous chunk generation).");
        }
        com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance().ensureWatchdog();
        com.cleanroommc.worldflow.compat.NoiseThreaderGuard.apply();
        LOGGER.info("[WorldFlow] Vectorized SIMD-friendly noise calculation engine initialized.");
        LOGGER.info("[WorldFlow] Gentle pre-generator initialised.");
    }

    @Mod.EventHandler
    public void serverStarted(net.minecraftforge.fml.common.event.FMLServerStartedEvent event) {
        try {
            net.minecraft.server.MinecraftServer server =
                    net.minecraftforge.fml.common.FMLCommonHandler.instance().getMinecraftServerInstance();
            if (server != null && server.worlds != null) {
                for (net.minecraft.world.WorldServer w : server.worlds) {
                    if (w != null) {
                        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SERVER_WORLD",
                                "dim", w.provider.getDimension(), "seed", w.getSeed(),
                                "worldName", w.getWorldInfo().getWorldName(),
                                "saveDir", w.getSaveHandler() != null ? w.getSaveHandler().getWorldDirectory() : "null");
                    }
                }
            }
        } catch (Throwable ignored) {}
        com.cleanroommc.worldflow.compat.NoiseThreaderGuard.apply();
    }

    @Mod.EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new CommandWorldFlow());
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SERVER_STARTING",
                "traceDir", com.cleanroommc.worldflow.debug.WorldFlowTrace.getTraceDir());
        // Singleplayer: the pool was shut down when the previous world was closed.
        // Re-arm the watchdog and keep the runtime state fresh for this world.
        com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance().ensureWatchdog();
        com.cleanroommc.worldflow.compat.NoiseThreaderGuard.apply();
    }

    @Mod.EventHandler
    public void serverStopping(net.minecraftforge.fml.common.event.FMLServerStoppingEvent event) {
        LOGGER.info("[WorldFlow] Draining parallel generation workers before shutdown.");
        try {
            net.minecraft.server.MinecraftServer server =
                    net.minecraftforge.fml.common.FMLCommonHandler.instance().getMinecraftServerInstance();
            if (server != null && server.worlds != null) {
                for (net.minecraft.world.WorldServer world : server.worlds) {
                    if (world != null) {
                        try {
                            com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance()
                                    .quiesceAndDrain(world, 15000L);
                        } catch (Throwable t) {
                            LOGGER.warn("[WorldFlow] World drain failed during shutdown for dimension {}",
                                    world.provider.getDimension(), t);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("[WorldFlow] Shutdown world drain failed", t);
        }
        com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.getInstance().shutdownAndAwait(15000L);
        com.cleanroommc.worldflow.pipeline.StageExecutors.INSTANCE.shutdown();
        com.cleanroommc.worldflow.pipeline.AsyncRegionLock.INSTANCE.clear();
        com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.clearAll();
        com.cleanroommc.worldflow.pipeline.isolation.WorkerGeneratorContext.clearAll();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SERVER_STOPPING", "traceDir",
                com.cleanroommc.worldflow.debug.WorldFlowTrace.getTraceDir());
        com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance().resetRuntimeState();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SERVER_STOPPED");
        com.cleanroommc.worldflow.debug.WorldFlowTrace.close();
    }
}
