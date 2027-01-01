package com.cleanroommc.worldflow.mixin.doomlike;

import jaredbgreat.dldungeons.builder.Builder;
import jaredbgreat.dldungeons.planner.Dungeon;
import jaredbgreat.dldungeons.util.cache.Coords;
import jaredbgreat.dldungeons.util.cache.WeakCache;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

/**
 * Parallel per-dungeon single-flight builder for DoomlikeDungeons: holds the
 * {@code DUNGEON_CACHE} monitor only for O(1) map lookup/insert while building distinct
 * dungeons concurrently across all worker threads.
 */
@Mixin(value = Builder.class, remap = false)
public abstract class DoomlikeBuilderMixin {

    @Shadow
    @Final
    private static WeakCache<Dungeon> DUNGEON_CACHE;

    @Unique
    private static final ConcurrentHashMap<Coords, CompletableFuture<Dungeon>> WORLDFLOW_IN_FLIGHT =
            new ConcurrentHashMap<>();
    @Unique
    private static final ThreadLocal<java.util.HashSet<Coords>> WORLDFLOW_ACTIVE_COORDS =
            ThreadLocal.withInitial(java.util.HashSet::new);

    @Inject(method = "buildDungeonChunk", at = @At("HEAD"), cancellable = true, remap = false)
    private static void worldflow$parallelBuildDungeonChunk(int cx, int cz, Coords dc, World world, CallbackInfo ci) throws Throwable {
        Dungeon dungeon;
        synchronized (DUNGEON_CACHE) {
            dungeon = DUNGEON_CACHE.get(dc);
        }
        if (dungeon == null) {
            java.util.HashSet<Coords> active = WORLDFLOW_ACTIVE_COORDS.get();
            if (!active.add(dc)) {
                ci.cancel();
                return;
            }
            try {
                CompletableFuture<Dungeon> mine = new CompletableFuture<>();
                CompletableFuture<Dungeon> existing = WORLDFLOW_IN_FLIGHT.putIfAbsent(dc, mine);
                if (existing != null) {
                    try {
                        dungeon = existing.get(15L, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (java.util.concurrent.TimeoutException te) {
                        ci.cancel();
                        return;
                    } catch (ExecutionException ee) {
                        throw ee.getCause() != null ? ee.getCause() : ee;
                    }
                } else {
                    try {
                        Dungeon created;
                        synchronized (DUNGEON_CACHE) {
                            created = DUNGEON_CACHE.get(dc);
                        }
                        if (created == null) {
                            created = new Dungeon(world, dc);
                            synchronized (DUNGEON_CACHE) {
                                Dungeon raced = DUNGEON_CACHE.get(dc);
                                if (raced != null) {
                                    created = raced;
                                } else {
                                    DUNGEON_CACHE.add(created);
                                }
                            }
                        }
                        dungeon = created;
                        mine.complete(created);
                    } catch (Throwable t) {
                        mine.completeExceptionally(t);
                        throw t;
                    } finally {
                        WORLDFLOW_IN_FLIGHT.remove(dc, mine);
                    }
                }
            } finally {
                active.remove(dc);
            }
        }
        if (dungeon != null) {
            dungeon.map.buildInChunk(dungeon, cx, cz);
        }
        ci.cancel();
    }
}
