package com.cleanroommc.worldflow.pipeline.compat;

import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cross-worker cache of solved, immutable 16-byte DynamicTrees {@code PoissonDiscChunkSet}
 * payloads keyed per {@link World} (weakly referenced so unloaded worlds are reclaimed).
 *
 * <p>Because each worker owns its own {@code PoissonDiscProvider} for mutable solver scratch
 * state, without this shared cache workers re-solve neighboring chunks up to 8x. Sharing
 * canonical {@code byte[16]} results cuts solving work sharply and improves cross-chunk
 * tree-spacing determinism.</p>
 */
public final class DynamicTreesDiscCache {

    private static final Map<World, ConcurrentHashMap<Long, byte[]>> WORLD_CACHES =
            Collections.synchronizedMap(new WeakHashMap<World, ConcurrentHashMap<Long, byte[]>>());

    private static final ThreadLocal<ConcurrentHashMap<Long, byte[]>> CURRENT_CACHE = new ThreadLocal<>();

    private DynamicTreesDiscCache() {
    }

    public static void bindWorld(World world) {
        if (world == null) {
            CURRENT_CACHE.remove();
            return;
        }
        ConcurrentHashMap<Long, byte[]> cache = WORLD_CACHES.get(world);
        if (cache == null) {
            synchronized (WORLD_CACHES) {
                cache = WORLD_CACHES.get(world);
                if (cache == null) {
                    cache = new ConcurrentHashMap<>();
                    WORLD_CACHES.put(world, cache);
                }
            }
        }
        CURRENT_CACHE.set(cache);
    }

    public static byte[] get(int chunkX, int chunkZ) {
        ConcurrentHashMap<Long, byte[]> cache = CURRENT_CACHE.get();
        return cache != null ? cache.get(ChunkPos.asLong(chunkX, chunkZ)) : null;
    }

    /**
     * Publishes a defensive 16-byte copy if absent, returning the canonical winning array
     * so all workers observe identical discs for the chunk.
     */
    public static byte[] publishOrGet(int chunkX, int chunkZ, byte[] data) {
        if (data == null || data.length != 16) {
            return data;
        }
        ConcurrentHashMap<Long, byte[]> cache = CURRENT_CACHE.get();
        if (cache == null) {
            return data;
        }
        long key = ChunkPos.asLong(chunkX, chunkZ);
        byte[] existing = cache.get(key);
        if (existing != null) {
            return existing;
        }
        byte[] copy = Arrays.copyOf(data, 16);
        byte[] raced = cache.putIfAbsent(key, copy);
        return raced != null ? raced : copy;
    }

    public static void putOverwrite(int chunkX, int chunkZ, byte[] data) {
        if (data == null || data.length != 16) {
            return;
        }
        ConcurrentHashMap<Long, byte[]> cache = CURRENT_CACHE.get();
        if (cache != null) {
            cache.put(ChunkPos.asLong(chunkX, chunkZ), Arrays.copyOf(data, 16));
        }
    }
}
