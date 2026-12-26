package com.cleanroommc.worldflow.mixin.universaltweaks;

import it.unimi.dsi.fastutil.ints.Int2ObjectArrayMap;
import mod.acgaming.universaltweaks.tweaks.world.chunks.tidy.UTWorldContext;
import mod.acgaming.universaltweaks.tweaks.world.chunks.tidy.mixin.UTTidyChunk;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free fast path for UniversalTweaks' {@code UTTidyChunk.worldData} accessed concurrently
 * by {@code PopulateChunkEvent.Pre} on WorldFlow workers and {@code WorldTickEvent} on the
 * server thread. Only first-time dimension initialization acquires the {@code worldData} monitor.
 */
@Mixin(value = UTTidyChunk.class, remap = false)
public abstract class UTTidyChunkMixin {

    @Shadow
    @Final
    private static Int2ObjectArrayMap<UTWorldContext> worldData;

    @Unique
    private static final ConcurrentHashMap<Integer, UTWorldContext> WORLDFLOW_FAST_CTX = new ConcurrentHashMap<>();

    /**
     * @author WorldFlow
     * @reason Lock-free hot-path lookup; keep worldData synchronized for external callers.
     */
    @Overwrite(remap = false)
    public static UTWorldContext createWorldContext(World world) {
        int dim = world.provider.getDimension();
        UTWorldContext fast = WORLDFLOW_FAST_CTX.get(dim);
        if (fast != null) {
            return fast;
        }
        synchronized (worldData) {
            UTWorldContext existing = worldData.get(dim);
            if (existing != null) {
                WORLDFLOW_FAST_CTX.putIfAbsent(dim, existing);
                return existing;
            }
            UTWorldContext ctx = new UTWorldContext();
            worldData.put(dim, ctx);
            WORLDFLOW_FAST_CTX.put(dim, ctx);
            return ctx;
        }
    }

    /**
     * @author WorldFlow
     * @reason Lock-free hot-path lookup; keep worldData synchronized for external callers.
     */
    @Overwrite(remap = false)
    public static UTWorldContext getWorldContext(World world) {
        int dim = world.provider.getDimension();
        UTWorldContext fast = WORLDFLOW_FAST_CTX.get(dim);
        if (fast != null) {
            return fast;
        }
        synchronized (worldData) {
            UTWorldContext ctx = worldData.get(dim);
            if (ctx != null) {
                WORLDFLOW_FAST_CTX.putIfAbsent(dim, ctx);
                return ctx;
            }
            ctx = new UTWorldContext();
            worldData.put(dim, ctx);
            WORLDFLOW_FAST_CTX.put(dim, ctx);
            return ctx;
        }
    }
}
