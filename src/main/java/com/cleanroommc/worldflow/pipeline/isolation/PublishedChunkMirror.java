package com.cleanroommc.worldflow.pipeline.isolation;

import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free mirror of server-published loaded chunks, updated on the server thread
 * from ChunkEvent.Load/Unload. Workers never touch ChunkProviderServer.loadedChunks
 * (Long2ObjectOpenHashMap) or ChunkProviderServer.getLoadedChunk() (which mutates
 * unloadQueued).
 */
public final class PublishedChunkMirror {
    private static final ConcurrentHashMap<World, ConcurrentHashMap<Long, Chunk>> BY_WORLD =
            new ConcurrentHashMap<>();

    private PublishedChunkMirror() {
    }

    public static void put(World world, Chunk chunk) {
        if (world == null || chunk == null) {
            return;
        }
        ConcurrentHashMap<Long, Chunk> map = BY_WORLD.computeIfAbsent(world, w -> new ConcurrentHashMap<>());
        map.put(ChunkPos.asLong(chunk.x, chunk.z), chunk);
    }

    public static Chunk get(World world, int chunkX, int chunkZ) {
        if (world == null) {
            return null;
        }
        ConcurrentHashMap<Long, Chunk> map = BY_WORLD.get(world);
        return map == null ? null : map.get(ChunkPos.asLong(chunkX, chunkZ));
    }

    public static void remove(World world, int chunkX, int chunkZ) {
        if (world == null) {
            return;
        }
        ConcurrentHashMap<Long, Chunk> map = BY_WORLD.get(world);
        if (map != null) {
            map.remove(ChunkPos.asLong(chunkX, chunkZ));
        }
    }

    public static void clear(World world) {
        if (world != null) {
            BY_WORLD.remove(world);
        }
    }

    public static void clearAll() {
        BY_WORLD.clear();
    }
}
