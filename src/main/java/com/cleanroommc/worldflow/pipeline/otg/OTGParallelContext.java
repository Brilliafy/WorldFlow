package com.cleanroommc.worldflow.pipeline.otg;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;
import com.pg85.otg.common.LocalWorld;
import com.pg85.otg.forge.generator.ForgeChunkBuffer;
import com.pg85.otg.forge.world.ForgeWorld;
import com.pg85.otg.generator.ChunkBuffer;
import com.pg85.otg.generator.ChunkProviderOTG;
import com.pg85.otg.util.ChunkCoordinate;
import net.minecraft.world.World;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Thread-local cache of ChunkProviderOTG instances and reflection helper for ForgeChunkBuffer.
 * ChunkProviderOTG retains internal noise arrays and RNG state during terrain generation;
 * providing per-worker instances enables true concurrent OTG base terrain generation.
 */
public class OTGParallelContext {

    /** Per-worker buffer currently used by the parallel OTG terrain path. */
    public static final ThreadLocal<ForgeChunkBuffer> CURRENT_BUFFER = new ThreadLocal<>();

    /** Epoch bumped on world unload / server stop so all worker threads drop stale ForgeWorlds. */
    private static final java.util.concurrent.atomic.AtomicLong WORLD_EPOCH =
            new java.util.concurrent.atomic.AtomicLong(0L);

    private static final class EpochMap<V> {
        long epoch = -1L;
        final java.util.Map<ForgeWorld, V> map = new java.util.IdentityHashMap<>();

        java.util.Map<ForgeWorld, V> current() {
            long cur = WORLD_EPOCH.get();
            if (this.epoch != cur) {
                this.map.clear();
                this.epoch = cur;
            }
            return this.map;
        }
    }

    /** Per-worker ObjectSpawner instances for lock-free parallel population. */
    private static final ThreadLocal<EpochMap<com.pg85.otg.generator.ObjectSpawner>> THREAD_LOCAL_SPAWNERS =
            ThreadLocal.withInitial(EpochMap::new);

    /** Always false in OTG-Flow DETERMINISTIC_PARALLEL mode. */
    public static boolean isStrictStockOtgWorld(net.minecraft.world.WorldServer world) {
        return false;
    }

    public static boolean isStrictStockOtgForgeWorld(ForgeWorld world) {
        return false;
    }

    public static com.pg85.otg.generator.ObjectSpawner getThreadLocalSpawner(ForgeWorld world) {
        if (world == null) {
            return null;
        }
        return THREAD_LOCAL_SPAWNERS.get().current().computeIfAbsent(world,
                w -> new com.pg85.otg.generator.ObjectSpawner(w.getConfigs(), (LocalWorld) w));
    }

    private static final ThreadLocal<EpochMap<ChunkProviderOTG>> THREAD_LOCAL_PROVIDERS =
            ThreadLocal.withInitial(EpochMap::new);
    private static volatile Constructor<ForgeChunkBuffer> bufferConstructor;
    private static volatile Method toChunkMethod;
    private static volatile boolean reflectionInit = false;

    private static void initReflection() {
        if (reflectionInit) {
            return;
        }
        synchronized (OTGParallelContext.class) {
            if (reflectionInit) {
                return;
            }
            try {
                bufferConstructor = ForgeChunkBuffer.class.getDeclaredConstructor(ChunkCoordinate.class);
                bufferConstructor.setAccessible(true);

                toChunkMethod = ForgeChunkBuffer.class.getDeclaredMethod("toChunk", World.class);
                toChunkMethod.setAccessible(true);

                reflectionInit = true;
            } catch (Throwable t) {
                WorldFlow.LOGGER.error("[WorldFlow] Failed to reflect ForgeChunkBuffer methods for OTG parallel generation", t);
            }
        }
    }

    public static ChunkProviderOTG getProvider(ForgeWorld world) {
        if (world == null) {
            return null;
        }
        java.util.Map<ForgeWorld, ChunkProviderOTG> map = THREAD_LOCAL_PROVIDERS.get().current();
        ChunkProviderOTG provider = map.get(world);
        if (provider == null) {
            provider = new ChunkProviderOTG(world.getConfigs(), (LocalWorld) world);
            map.put(world, provider);
        }
        return provider;
    }

    public static Chunk generateOTGChunk(ForgeWorld world, int chunkX, int chunkZ) {
        initReflection();
        Constructor<ForgeChunkBuffer> constructor = bufferConstructor;
        Method toChunk = toChunkMethod;
        if (constructor == null || toChunk == null) {
            return null;
        }

        ChunkCoordinate coord = ChunkCoordinate.fromChunkCoords(chunkX, chunkZ);
        try {
            ForgeChunkBuffer buffer = constructor.newInstance(coord);
            ChunkProviderOTG provider = getProvider(world);
            CURRENT_BUFFER.set(buffer);
            try {
                provider.generate((ChunkBuffer) buffer);
            } finally {
                CURRENT_BUFFER.remove();
            }
            Chunk chunk = (Chunk) toChunk.invoke(buffer, world.getWorld());
            if (chunk != null) {
                fillBiomeArray(world, chunk);
                chunk.generateSkylightMap();
            }
            return chunk;
        } catch (Throwable t) {
            WorldFlow.LOGGER.error("[WorldFlow] Error during concurrent OTG chunk generation [{}, {}]", chunkX, chunkZ, t);
            return null;
        }
    }

    /**
     * Saved-id biome array per chunk. Keys include the Minecraft World + ChunkPos so
     * Overworld/Nether/End and sequential worlds in the same JVM cannot contaminate
     * each other's biomes.
     */
    private static final java.util.concurrent.ConcurrentHashMap<Object, java.util.concurrent.ConcurrentHashMap<Long, byte[]>> BIOME_ARRAY_CACHE_BY_WORLD =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Object, java.util.concurrent.ConcurrentHashMap<Long, short[]>> OTG_CHUNK_BIOMES_BY_WORLD =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Object, java.util.concurrent.ConcurrentLinkedQueue<Long>> BIOME_ARRAY_ORDER_BY_WORLD =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Object, java.util.concurrent.ConcurrentLinkedQueue<Long>> OTG_CHUNK_BIOMES_ORDER_BY_WORLD =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Object, java.util.concurrent.atomic.AtomicInteger> BIOME_ARRAY_COUNT_BY_WORLD =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Object, java.util.concurrent.atomic.AtomicInteger> OTG_CHUNK_BIOMES_COUNT_BY_WORLD =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static <V> void putBounded(java.util.concurrent.ConcurrentHashMap<Long, V> map,
            java.util.concurrent.ConcurrentLinkedQueue<Long> order,
            java.util.concurrent.atomic.AtomicInteger count,
            long key, V value, int max) {
        if (map.putIfAbsent(key, value) == null) {
            count.incrementAndGet();
            order.add(key);
            if (count.get() > max) {
                int target = Math.max(1, (int) (max * 0.8d));
                int budget = Math.max(1, count.get() - target);
                while (count.get() > target && budget-- > 0) {
                    Long old = order.poll();
                    if (old == null) break;
                    if (map.remove(old) != null) count.decrementAndGet();
                }
            }
        }
    }

    private static Object worldflow$worldKey(ForgeWorld world) {
        if (world == null) {
            return null;
        }
        try {
            World mcWorld = world.getWorld();
            if (mcWorld != null) {
                return mcWorld;
            }
        } catch (Throwable ignored) {
        }
        return world;
    }

    /**
     * All biome generators share one instance; the patched OTG layer chain keeps its
     * seed scratch per thread and the cached generator keeps a per-thread chunk map,
     * so this is lock-free now.
     */
    public static int[] getBiomesSynchronized(com.pg85.otg.generator.biome.BiomeGenerator generator,
                                              int[] array, int x, int z, int sizeX, int sizeZ,
                                              com.pg85.otg.generator.biome.OutputType type) {
        return generator.getBiomes(array, x, z, sizeX, sizeZ, type);
    }

    /** OTG-Flow is a hard dependency; OTG terrain + structures + populate always run parallel. */
    public static boolean canParallelOtgPopulate() {
        return true;
    }

    /** Releases caches owned by a single unloaded dimension world. */
    public static void clearWorld(net.minecraft.world.WorldServer world) {
        if (world == null) return;
        TREE_WARMED.remove(world);
        BIOME_ARRAY_CACHE_BY_WORLD.remove(world);
        OTG_CHUNK_BIOMES_BY_WORLD.remove(world);
        BIOME_ARRAY_ORDER_BY_WORLD.remove(world);
        OTG_CHUNK_BIOMES_ORDER_BY_WORLD.remove(world);
        BIOME_ARRAY_COUNT_BY_WORLD.remove(world);
        OTG_CHUNK_BIOMES_COUNT_BY_WORLD.remove(world);
        WORLD_EPOCH.incrementAndGet();
    }

    /** Releases all world-scoped caches (singleplayer world reload / server stop). */
    public static void clearWorldCaches() {
        BIOME_ARRAY_CACHE_BY_WORLD.clear();
        OTG_CHUNK_BIOMES_BY_WORLD.clear();
        BIOME_ARRAY_ORDER_BY_WORLD.clear();
        OTG_CHUNK_BIOMES_ORDER_BY_WORLD.clear();
        BIOME_ARRAY_COUNT_BY_WORLD.clear();
        OTG_CHUNK_BIOMES_COUNT_BY_WORLD.clear();
        TREE_WARMED.clear();
        WORLD_EPOCH.incrementAndGet();
        CURRENT_BUFFER.remove();
        THREAD_LOCAL_SPAWNERS.remove();
        THREAD_LOCAL_PROVIDERS.remove();
    }

    /** Worlds whose OTG tree resources were already pre-loaded. */
    private static final java.util.concurrent.ConcurrentHashMap<net.minecraft.world.WorldServer, Boolean> TREE_WARMED =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Eagerly performs OTG's one-time {@code TreeGen.loadTrees} work on the calling
     * thread, before the generation pools start accepting chunks. The loaded arrays
     * are read-only afterwards, so workers never race on lazy initialization.
     */
    public static void warmTreeResources(net.minecraft.world.WorldServer world) {
        if (world == null || TREE_WARMED.putIfAbsent(world, Boolean.TRUE) != null) {
            return;
        }
        com.cleanroommc.worldflow.compat.NoiseThreaderGuard.apply();
        boolean ok = false;
        try {
            if (!(com.pg85.otg.OTG.getEngine() instanceof com.pg85.otg.forge.ForgeEngine)) {
                return;
            }
            ForgeWorld forgeWorld = ((com.pg85.otg.forge.ForgeEngine) com.pg85.otg.OTG.getEngine()).getWorld(world);
            if (forgeWorld == null) {
                return;
            }
            com.pg85.otg.network.ConfigProvider configs = forgeWorld.getConfigs();
            if (configs == null) {
                return;
            }
            com.pg85.otg.common.LocalBiome[] biomes = configs.getBiomeArrayByOTGId();
            if (biomes == null) {
                return;
            }
            String worldName = forgeWorld.getName();
            java.util.Set<Object> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            int warmed = 0;
            for (com.pg85.otg.common.LocalBiome biome : biomes) {
                if (biome == null) {
                    continue;
                }
                com.pg85.otg.configuration.biome.BiomeConfig config = biome.getBiomeConfig();
                if (config == null || config.resourceSequence == null) {
                    continue;
                }
                for (Object resource : config.resourceSequence) {
                    if (resource instanceof WorldFlowTreeState && seen.add(resource)) {
                        ((WorldFlowTreeState) resource).worldflow$warmLoad(worldName);
                        warmed++;
                    }
                }
            }
            ok = true;
            WorldFlow.LOGGER.info("[WorldFlow] Pre-warmed {} OTG tree resource(s) for world {}", warmed, worldName);
        } catch (Throwable t) {
            WorldFlow.LOGGER.warn("[WorldFlow] OTG tree pre-warm failed; safe lazy init will be used", t);
        } finally {
            if (!ok) {
                TREE_WARMED.remove(world);
            }
        }
    }

    public static void removeChunkBiomes(ForgeWorld world, int chunkX, int chunkZ) {
        if (world == null) return;
        long key = ChunkPos.asLong(chunkX, chunkZ);
        Object worldKey = worldflow$worldKey(world);
        java.util.concurrent.ConcurrentHashMap<Long, short[]> shorts = OTG_CHUNK_BIOMES_BY_WORLD.get(worldKey);
        if (shorts != null && shorts.remove(key) != null) {
            java.util.concurrent.atomic.AtomicInteger c = OTG_CHUNK_BIOMES_COUNT_BY_WORLD.get(worldKey);
            if (c != null) c.decrementAndGet();
        }
        java.util.concurrent.ConcurrentHashMap<Long, byte[]> bytes = BIOME_ARRAY_CACHE_BY_WORLD.get(worldKey);
        if (bytes != null && bytes.remove(key) != null) {
            java.util.concurrent.atomic.AtomicInteger c = BIOME_ARRAY_COUNT_BY_WORLD.get(worldKey);
            if (c != null) c.decrementAndGet();
        }
    }

    public static short[] getChunkOTGBiomes(ForgeWorld world, int chunkX, int chunkZ) {
        if (world == null) return null;
        Object worldKey = worldflow$worldKey(world);
        java.util.concurrent.ConcurrentHashMap<Long, short[]> worldCache =
                OTG_CHUNK_BIOMES_BY_WORLD.computeIfAbsent(worldKey, k -> new java.util.concurrent.ConcurrentHashMap<>());
        long key = ChunkPos.asLong(chunkX, chunkZ);
        short[] cached = worldCache.get(key);
        if (cached != null) {
            return cached;
        }

        com.pg85.otg.generator.biome.BiomeGenerator biomeGenerator = world.getBiomeGenerator();
        if (biomeGenerator == null) {
            return null;
        }

        int[] biomeArray;
        cached = worldCache.get(key);
        if (cached != null) return cached;
        biomeArray = getBiomesSynchronized(biomeGenerator, null, chunkX * 16, chunkZ * 16, 16, 16,
                com.pg85.otg.generator.biome.OutputType.DEFAULT_FOR_WORLD);
        if (biomeArray == null || biomeArray.length < 256) {
            return null;
        }
        short[] arr = new short[256];
        for (int i = 0; i < 256; i++) {
            arr[i] = (short) biomeArray[i];
        }
        java.util.concurrent.ConcurrentLinkedQueue<Long> order =
                OTG_CHUNK_BIOMES_ORDER_BY_WORLD.computeIfAbsent(worldKey, k -> new java.util.concurrent.ConcurrentLinkedQueue<>());
        java.util.concurrent.atomic.AtomicInteger count =
                OTG_CHUNK_BIOMES_COUNT_BY_WORLD.computeIfAbsent(worldKey, k -> new java.util.concurrent.atomic.AtomicInteger());
        putBounded(worldCache, order, count, key, arr, CacheBudget.biomeArrayCacheMax());
        short[] resolved = worldCache.get(key);
        return resolved != null ? resolved : arr;
    }

    public static void fillBiomeArray(ForgeWorld world, Chunk chunk) {
        if (world == null || chunk == null) {
            return;
        }
        byte[] chunkBiomeArray = chunk.getBiomeArray();
        com.pg85.otg.network.ConfigProvider configProvider = world.getConfigs();
        if (configProvider == null) {
            return;
        }

        Object worldKey = worldflow$worldKey(world);
        java.util.concurrent.ConcurrentHashMap<Long, byte[]> worldCache =
                BIOME_ARRAY_CACHE_BY_WORLD.computeIfAbsent(worldKey, k -> new java.util.concurrent.ConcurrentHashMap<>());
        long cacheKey = ChunkPos.asLong(chunk.x, chunk.z);
        byte[] saved = worldCache.get(cacheKey);
        if (saved == null) {
            short[] otgIds = getChunkOTGBiomes(world, chunk.x, chunk.z);
            if (otgIds == null) {
                return;
            }
            saved = new byte[chunkBiomeArray.length];
            for (int i = 0; i < saved.length && i < otgIds.length; ++i) {
                com.pg85.otg.common.LocalBiome biome = configProvider.getBiomeByOTGIdOrNull(otgIds[i] & 0xFFFF);
                saved[i] = (byte) (biome != null && biome.getIds() != null ? biome.getIds().getSavedId() : 0);
            }
            java.util.concurrent.ConcurrentLinkedQueue<Long> order =
                    BIOME_ARRAY_ORDER_BY_WORLD.computeIfAbsent(worldKey, k -> new java.util.concurrent.ConcurrentLinkedQueue<>());
            java.util.concurrent.atomic.AtomicInteger count =
                    BIOME_ARRAY_COUNT_BY_WORLD.computeIfAbsent(worldKey, k -> new java.util.concurrent.atomic.AtomicInteger());
            putBounded(worldCache, order, count, cacheKey, saved, CacheBudget.biomeArrayCacheMax());
            byte[] resolved = worldCache.get(cacheKey);
            if (resolved != null) {
                saved = resolved;
            }
        }
        System.arraycopy(saved, 0, chunkBiomeArray, 0, Math.min(saved.length, chunkBiomeArray.length));
    }

    public static void clear() {
        THREAD_LOCAL_PROVIDERS.get().current().clear();
    }

    public static void clearCurrentThreadCaches() {
        CURRENT_BUFFER.remove();
        THREAD_LOCAL_SPAWNERS.remove();
        THREAD_LOCAL_PROVIDERS.remove();
    }
}
