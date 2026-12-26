package com.cleanroommc.worldflow.mixin.battletowers;

import atomicstryker.battletowers.common.AS_BattleTowersCore;
import atomicstryker.battletowers.common.WorldGenHandler;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.common.config.Configuration;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes BattleTowers' {@link WorldGenHandler} safe for parallel execution across worker
 * threads: replaces the unsynchronized static {@code worldMap} with a {@link ConcurrentHashMap},
 * caches biome/provider allowlists lock-free while synchronizing rare Forge config reads,
 * synchronizes rare tower-placement attempts around the shared {@code AS_WorldGenTower},
 * and eliminates the {@code Thread.yield()} spinlock in {@code obtainTowerPosListAccess}.
 * Paired with WorldFlow's coordinate-seeded {@code ThreadLocalWorldRandom} for {@code world.rand}.
 */
@Mixin(value = WorldGenHandler.class, remap = false, priority = 1100)
public abstract class BattleTowersWorldGenMixin {

    @Shadow
    @Final
    @Mutable
    private static Map<Integer, ?> worldMap;

    @Shadow
    private HashMap<String, Boolean> biomesMap;

    @Shadow
    private HashMap<String, Boolean> providerMap;

    @Unique
    private final ConcurrentHashMap<Biome, Boolean> worldflow$biomesCache = new ConcurrentHashMap<>();

    @Unique
    private final ConcurrentHashMap<Class<?>, Boolean> worldflow$providersCache = new ConcurrentHashMap<>();

    @Unique
    private static volatile java.lang.reflect.Field worldflow$whPositionsField;
    @Unique
    private static volatile java.lang.reflect.Field worldflow$tpXField;
    @Unique
    private static volatile java.lang.reflect.Field worldflow$tpZField;

    @Unique
    private static final Object WORLDFLOW_CONFIG_LOCK = new Object();

    @Unique
    private static final Object WORLDFLOW_TOWER_GEN_LOCK = new Object();

    @Inject(method = "<clinit>", at = @At("RETURN"), remap = false)
    private static void worldflow$concurrentWorldMap(CallbackInfo ci) {
        worldMap = new ConcurrentHashMap<>();
    }

    @Inject(method = "getIsChunkProviderAllowed", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$getIsChunkProviderAllowed(IChunkProvider chunkProvider, CallbackInfoReturnable<Boolean> cir) {
        Class<?> cls = chunkProvider.getClass();
        Boolean cached = this.worldflow$providersCache.get(cls);
        if (cached != null) {
            cir.setReturnValue(cached);
            return;
        }
        synchronized (WORLDFLOW_CONFIG_LOCK) {
            cached = this.worldflow$providersCache.get(cls);
            if (cached != null) {
                cir.setReturnValue(cached);
                return;
            }
            String name = cls.getSimpleName();
            Configuration config = AS_BattleTowersCore.instance.configuration;
            config.load();
            boolean result = config.get("ChunkProviderAllowed", name, true).getBoolean(true);
            config.save();
            this.worldflow$providersCache.put(cls, result);
            cir.setReturnValue(result);
        }
    }

    @Inject(method = "getIsBiomeAllowed", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$getIsBiomeAllowed(Biome target, CallbackInfoReturnable<Boolean> cir) {
        Boolean cached = this.worldflow$biomesCache.get(target);
        if (cached != null) {
            cir.setReturnValue(cached);
            return;
        }
        synchronized (WORLDFLOW_CONFIG_LOCK) {
            cached = this.worldflow$biomesCache.get(target);
            if (cached != null) {
                cir.setReturnValue(cached);
                return;
            }
            String name = target.getRegistryName().getPath();
            Configuration config = AS_BattleTowersCore.instance.configuration;
            config.load();
            boolean result = config.get("BiomeSpawnAllowed", name, true).getBoolean(true);
            config.save();
            this.worldflow$biomesCache.put(target, result);
            cir.setReturnValue(result);
        }
    }

    /**
     * @author WorldFlow
     * @reason Scan surface height via ExtendedBlockStorage / MutableBlockPos instead of allocating per Y step.
     */
    @Overwrite
    private int getSurfaceBlockHeight(World world, int x, int z) {
        int ccx = x >> 4;
        int ccz = z >> 4;
        Chunk ch = world.getChunkProvider().getLoadedChunk(ccx, ccz);
        int h = 50;
        if (ch != null && !ThreadLocalWorldView.hasStagedOverlayForChunk(ccx, ccz)) {
            ExtendedBlockStorage[] secs = ch.getBlockStorageArray();
            int lx = x & 15;
            int lz = z & 15;
            while (++h < 256) {
                ExtendedBlockStorage sec = secs[h >> 4];
                if (sec == null || sec == Chunk.NULL_BLOCK_STORAGE
                        || sec.get(lx, h & 15, lz).getBlock() == Blocks.AIR) {
                    return h - 1;
                }
            }
            return h - 1;
        }
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        while (++h < 256) {
            mpos.setPos(x, h, z);
            if (world.getBlockState(mpos).getBlock() == Blocks.AIR) {
                return h - 1;
            }
        }
        return h - 1;
    }

    @Inject(method = "canTowerSpawnAt", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$fastRejectTowerSpawn(@Coerce Object worldHandle, World world,
                                                int xActual, int zActual,
                                                CallbackInfoReturnable<Object> cir) {
        BlockPos spawn = world.getSpawnPoint();
        long sdx = (long) spawn.getX() - xActual;
        long sdz = (long) spawn.getZ() - zActual;
        long minSpawn = AS_BattleTowersCore.instance.minDistanceFromSpawn;
        if (minSpawn > 0 && sdx * sdx + sdz * sdz < minSpawn * minSpawn) {
            cir.setReturnValue(null);
            return;
        }
        int minBetween = AS_BattleTowersCore.instance.minDistanceBetweenTowers;
        if (minBetween <= 0 || worldHandle == null) {
            return;
        }
        try {
            java.lang.reflect.Field posListField = worldflow$whPositionsField;
            if (posListField == null) {
                posListField = worldHandle.getClass().getDeclaredField("towerPositions");
                posListField.setAccessible(true);
                worldflow$whPositionsField = posListField;
            }
            @SuppressWarnings("unchecked")
            java.util.ArrayList<Object> list = (java.util.ArrayList<Object>) posListField.get(worldHandle);
            if (list == null || list.isEmpty()) {
                return;
            }
            long minBetweenSq = (long) minBetween * (long) minBetween;
            java.util.concurrent.locks.ReentrantLock lock = worldflow$towerLock(worldHandle);
            lock.lock();
            try {
                java.lang.reflect.Field fx = worldflow$tpXField;
                java.lang.reflect.Field fz = worldflow$tpZField;
                for (int i = 0, n = list.size(); i < n; i++) {
                    Object temp = list.get(i);
                    if (fx == null) {
                        Class<?> tpCls = temp.getClass();
                        fx = tpCls.getDeclaredField("x");
                        fz = tpCls.getDeclaredField("z");
                        fx.setAccessible(true);
                        fz.setAccessible(true);
                        worldflow$tpXField = fx;
                        worldflow$tpZField = fz;
                    }
                    long dx = (long) fx.getInt(temp) - xActual;
                    long dz = (long) fz.getInt(temp) - zActual;
                    if (dx * dx + dz * dz < minBetweenSq) {
                        cir.setReturnValue(null);
                        return;
                    }
                }
            } finally {
                lock.unlock();
            }
        } catch (Throwable ignored) {
            // Fall through to original method on unexpected schema change.
        }
    }

    @Unique
    private static final ThreadLocal<atomicstryker.battletowers.common.AS_WorldGenTower> WORLDFLOW_TOWER_GEN =
            ThreadLocal.withInitial(atomicstryker.battletowers.common.AS_WorldGenTower::new);

    @org.spongepowered.asm.mixin.injection.Redirect(
            method = {"attemptToSpawnTower", "generateSurface"},
            at = @At(
                    value = "FIELD",
                    target = "Latomicstryker/battletowers/common/WorldGenHandler;generator:Latomicstryker/battletowers/common/AS_WorldGenTower;",
                    opcode = org.objectweb.asm.Opcodes.GETFIELD
            ),
            remap = false,
            require = 0
    )
    private atomicstryker.battletowers.common.AS_WorldGenTower worldflow$threadLocalGenerator(WorldGenHandler self) {
        return WORLDFLOW_TOWER_GEN.get();
    }

    @Unique
    private static final java.util.Map<Object, java.util.concurrent.locks.ReentrantLock> WORLDFLOW_TOWER_LOCKS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Object, java.util.concurrent.locks.ReentrantLock>());

    @Unique
    private static java.util.concurrent.locks.ReentrantLock worldflow$towerLock(Object worldHandle) {
        synchronized (WORLDFLOW_TOWER_LOCKS) {
            java.util.concurrent.locks.ReentrantLock l = WORLDFLOW_TOWER_LOCKS.get(worldHandle);
            if (l == null) {
                l = new java.util.concurrent.locks.ReentrantLock();
                WORLDFLOW_TOWER_LOCKS.put(worldHandle, l);
            }
            return l;
        }
    }

    @Inject(method = "obtainTowerPosListAccess", at = @At("HEAD"), cancellable = true, remap = false)
    private static void worldflow$safeObtain(@Coerce Object worldHandle, CallbackInfo ci) {
        if (worldHandle != null) {
            worldflow$towerLock(worldHandle).lock();
        }
        ci.cancel();
    }

    @Inject(method = "releaseTowerPosListAccess", at = @At("HEAD"), cancellable = true, remap = false)
    private static void worldflow$safeRelease(@Coerce Object worldHandle, CallbackInfo ci) {
        if (worldHandle != null) {
            java.util.concurrent.locks.ReentrantLock l = worldflow$towerLock(worldHandle);
            if (l.isHeldByCurrentThread()) {
                l.unlock();
            }
        }
        ci.cancel();
    }
}
