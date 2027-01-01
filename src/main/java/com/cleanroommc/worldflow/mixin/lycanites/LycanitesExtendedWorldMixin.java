package com.cleanroommc.worldflow.mixin.lycanites;

import com.lycanitesmobs.ExtendedWorld;
import com.lycanitesmobs.core.dungeon.instance.DungeonInstance;
import com.lycanitesmobs.core.entity.BossEntry;
import com.lycanitesmobs.core.mobevent.MobEventPlayerClient;
import com.lycanitesmobs.core.mobevent.MobEventPlayerServer;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.storage.WorldSavedData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Makes LycanitesMobs' {@link ExtendedWorld} thread-safe for parallel dungeon generation and
 * replaces the O(D) per-chunk {@code dungeons.values()} linear scan with an O(1) amortized
 * 16x16-chunk spatial bucket index (zero allocation when empty or no nearby dungeons exist).
 */
@Mixin(value = ExtendedWorld.class, remap = false)
public abstract class LycanitesExtendedWorldMixin extends WorldSavedData {

    public LycanitesExtendedWorldMixin(String name) {
        super(name);
    }

    @Shadow
    @Final
    private static String EXT_PROP_NAME;

    @Shadow
    @Final
    @Mutable
    private static Map<World, ExtendedWorld> loadedExtWorlds;

    @Shadow
    public World world;

    @Shadow
    public Map<String, MobEventPlayerServer> serverMobEventPlayers;

    @Shadow
    public Map<String, MobEventPlayerClient> clientMobEventPlayers;

    @Shadow
    public Map<UUID, BossEntry> bosses;

    @Shadow
    public Map<UUID, DungeonInstance> dungeons;

    @Unique
    private static final int WORLDFLOW_BUCKET_SHIFT = 4; // 16x16 chunks per bucket

    @Unique
    private volatile ConcurrentHashMap<Long, CopyOnWriteArrayList<DungeonInstance>> worldflow$dungeonBuckets;

    @Unique
    private volatile CopyOnWriteArrayList<DungeonInstance> worldflow$unboundedDungeons;

    @Unique
    private volatile int worldflow$indexedDungeonCount;

    @Unique
    private volatile boolean worldflow$bucketsDirty;

    @Unique
    private Object worldflow$indexLock;

    @Inject(method = "<clinit>", at = @At("RETURN"), remap = false)
    private static void worldflow$concurrentLoadedWorlds(CallbackInfo ci) {
        loadedExtWorlds = new ConcurrentHashMap<>();
    }

    @Inject(method = {"<init>(Ljava/lang/String;)V", "<init>(Lnet/minecraft/world/World;)V"},
            at = @At("RETURN"), remap = false)
    private void worldflow$concurrentMaps(CallbackInfo ci) {
        this.serverMobEventPlayers = new ConcurrentHashMap<>();
        this.clientMobEventPlayers = new ConcurrentHashMap<>();
        this.bosses = new ConcurrentHashMap<>();
        this.dungeons = new ConcurrentHashMap<>();
        this.worldflow$dungeonBuckets = new ConcurrentHashMap<>();
        this.worldflow$unboundedDungeons = new CopyOnWriteArrayList<>();
        this.worldflow$indexedDungeonCount = 0;
        this.worldflow$bucketsDirty = false;
        this.worldflow$indexLock = new Object();
    }

    @Inject(method = "addDungeonInstance", at = @At("RETURN"), remap = false)
    private void worldflow$markDungeonIndexDirty(DungeonInstance dungeonInstance, UUID uuid, CallbackInfo ci) {
        this.worldflow$bucketsDirty = true;
    }

    @Unique
    private static long worldflow$packBucket(int bx, int bz) {
        return ((long) bx << 32) ^ (bz & 0xFFFFFFFFL);
    }

    @Unique
    private void worldflow$rebuildDungeonIndex() {
        Object lock = this.worldflow$indexLock;
        if (lock == null) {
            synchronized (this) {
                lock = this.worldflow$indexLock;
                if (lock == null) {
                    lock = new Object();
                    this.worldflow$indexLock = lock;
                }
            }
        }
        synchronized (lock) {
            int curSize = this.dungeons.size();
            if (!this.worldflow$bucketsDirty && this.worldflow$indexedDungeonCount == curSize) {
                return;
            }
            ConcurrentHashMap<Long, CopyOnWriteArrayList<DungeonInstance>> buckets = new ConcurrentHashMap<>();
            CopyOnWriteArrayList<DungeonInstance> unbounded = new CopyOnWriteArrayList<>();
            for (DungeonInstance inst : this.dungeons.values()) {
                if (inst == null) {
                    continue;
                }
                if (inst.world == null) {
                    synchronized (inst) {
                        if (inst.world == null) {
                            inst.init(this.world);
                        }
                    }
                }
                if (inst.chunkMin == null || inst.chunkMax == null) {
                    unbounded.add(inst);
                    continue;
                }
                int minBx = inst.chunkMin.x >> WORLDFLOW_BUCKET_SHIFT;
                int maxBx = inst.chunkMax.x >> WORLDFLOW_BUCKET_SHIFT;
                int minBz = inst.chunkMin.z >> WORLDFLOW_BUCKET_SHIFT;
                int maxBz = inst.chunkMax.z >> WORLDFLOW_BUCKET_SHIFT;
                // Guard against absurd bounding boxes flooding buckets
                if ((long) (maxBx - minBx + 1) * (long) (maxBz - minBz + 1) > 64L) {
                    unbounded.add(inst);
                    continue;
                }
                for (int bx = minBx; bx <= maxBx; bx++) {
                    for (int bz = minBz; bz <= maxBz; bz++) {
                        buckets.computeIfAbsent(worldflow$packBucket(bx, bz), k -> new CopyOnWriteArrayList<>()).add(inst);
                    }
                }
            }
            this.worldflow$dungeonBuckets = buckets;
            this.worldflow$unboundedDungeons = unbounded;
            this.worldflow$indexedDungeonCount = this.dungeons.size();
            this.worldflow$bucketsDirty = false;
        }
    }

    @Unique
    private static volatile World worldflow$lastWorld;
    @Unique
    private static volatile ExtendedWorld worldflow$lastExtWorld;

    /**
     * @author WorldFlow
     * @reason Lock-free hot-path lookup without racing non-concurrent map resize;
     *         synchronize map lookup and one-time WorldSavedData initialization.
     */
    @Overwrite(remap = false)
    public static ExtendedWorld getForWorld(World world) {
        if (world == null) {
            return null;
        }
        if (world == worldflow$lastWorld) {
            ExtendedWorld fast = worldflow$lastExtWorld;
            if (fast != null) {
                return fast;
            }
        }
        synchronized (loadedExtWorlds) {
            ExtendedWorld cached = loadedExtWorlds.get(world);
            if (cached != null) {
                worldflow$lastExtWorld = cached;
                worldflow$lastWorld = world;
                return cached;
            }
            WorldSavedData data = world.getPerWorldStorage().getOrLoadData(ExtendedWorld.class, EXT_PROP_NAME);
            if (data != null) {
                cached = (ExtendedWorld) data;
                cached.world = world;
                cached.init();
            } else {
                cached = new ExtendedWorld(world);
                world.getPerWorldStorage().setData(EXT_PROP_NAME, cached);
            }
            loadedExtWorlds.put(world, cached);
            worldflow$lastExtWorld = cached;
            worldflow$lastWorld = world;
            return cached;
        }
    }

    /**
     * @author WorldFlow
     * @reason O(1) spatial bucket lookup instead of O(D) full-map scan; zero alloc on empty/miss.
     */
    @Overwrite(remap = false)
    public List<DungeonInstance> getNearbyDungeonInstances(ChunkPos chunkPos, int range) {
        int curSize = this.dungeons.size();
        if (curSize == 0) {
            return Collections.emptyList();
        }
        if (this.worldflow$bucketsDirty || this.worldflow$indexedDungeonCount != curSize) {
            worldflow$rebuildDungeonIndex();
        }
        ConcurrentHashMap<Long, CopyOnWriteArrayList<DungeonInstance>> buckets = this.worldflow$dungeonBuckets;
        CopyOnWriteArrayList<DungeonInstance> unbounded = this.worldflow$unboundedDungeons;
        if (buckets == null) {
            return Collections.emptyList();
        }
        int minBx = (chunkPos.x - range) >> WORLDFLOW_BUCKET_SHIFT;
        int maxBx = (chunkPos.x + range) >> WORLDFLOW_BUCKET_SHIFT;
        int minBz = (chunkPos.z - range) >> WORLDFLOW_BUCKET_SHIFT;
        int maxBz = (chunkPos.z + range) >> WORLDFLOW_BUCKET_SHIFT;
        boolean singleBucket = (minBx == maxBx && minBz == maxBz);

        List<DungeonInstance> nearby = null;
        Set<DungeonInstance> seen = null;

        for (int bx = minBx; bx <= maxBx; bx++) {
            for (int bz = minBz; bz <= maxBz; bz++) {
                CopyOnWriteArrayList<DungeonInstance> list = buckets.get(worldflow$packBucket(bx, bz));
                if (list == null) {
                    continue;
                }
                for (int i = 0, n = list.size(); i < n; i++) {
                    DungeonInstance inst = list.get(i);
                    if (inst == null || !inst.isChunkPosWithin(chunkPos, range)) {
                        continue;
                    }
                    if (!singleBucket) {
                        if (seen == null) {
                            seen = Collections.newSetFromMap(new IdentityHashMap<>());
                        }
                        if (!seen.add(inst)) {
                            continue;
                        }
                    }
                    if (nearby == null) {
                        nearby = new ArrayList<>(4);
                    }
                    nearby.add(inst);
                }
            }
        }
        if (unbounded != null && !unbounded.isEmpty()) {
            for (int i = 0, n = unbounded.size(); i < n; i++) {
                DungeonInstance inst = unbounded.get(i);
                if (inst == null) {
                    continue;
                }
                if (inst.world == null) {
                    synchronized (inst) {
                        if (inst.world == null) {
                            inst.init(this.world);
                        }
                    }
                }
                if (inst.isChunkPosWithin(chunkPos, range)) {
                    if (nearby == null) {
                        nearby = new ArrayList<>(4);
                    }
                    nearby.add(inst);
                }
            }
        }
        return nearby != null ? nearby : Collections.emptyList();
    }
}
