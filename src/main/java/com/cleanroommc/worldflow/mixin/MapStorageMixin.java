package com.cleanroommc.worldflow.mixin;

import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.storage.ISaveHandler;
import net.minecraft.world.storage.MapStorage;
import net.minecraft.world.storage.WorldSavedData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;

/**
 * Lock-free concurrent MapStorage: concurrent maps + copy-on-write list, no monitor
 * leak on exceptions and snapshot iteration for saveAllData.
 */
@Mixin(MapStorage.class)
public abstract class MapStorageMixin {

    @Shadow
    @Final
    protected ISaveHandler saveHandler;

    @Shadow
    @Mutable
    protected Map<String, WorldSavedData> loadedDataMap;

    @Shadow
    @Final
    @Mutable
    private List<WorldSavedData> loadedDataList;

    @Shadow
    @Final
    @Mutable
    private Map<String, Short> idCounts;

    private final ConcurrentHashMap<String, CompletableFuture<WorldSavedData>> worldflow$loading =
            new ConcurrentHashMap<>();

    @Inject(method = "<init>", at = @At("RETURN"))
    private void worldflow$onInit(ISaveHandler saveHandlerIn, CallbackInfo ci) {
        this.worldflow$makeConcurrent();
    }

    /** Replaces constructor fields atomically after loadIdCounts(). */
    private void worldflow$makeConcurrent() {
        Map<String, WorldSavedData> oldMap = this.loadedDataMap;
        this.loadedDataMap = new ConcurrentHashMap<>();
        if (oldMap != null) this.loadedDataMap.putAll(oldMap);
        List<WorldSavedData> oldList = this.loadedDataList;
        this.loadedDataList = new CopyOnWriteArrayList<>();
        if (oldList != null) this.loadedDataList.addAll(oldList);
        Map<String, Short> oldIds = this.idCounts;
        this.idCounts = new ConcurrentHashMap<>();
        if (oldIds != null) this.idCounts.putAll(oldIds);
    }

    private void worldflow$addLoadedData(WorldSavedData data) {
        if (data == null) return;
        if (this.loadedDataList instanceof CopyOnWriteArrayList) {
            ((CopyOnWriteArrayList<WorldSavedData>) this.loadedDataList).addIfAbsent(data);
        } else if (!this.loadedDataList.contains(data)) {
            this.loadedDataList.add(data);
        }
    }

    @Nullable
    private WorldSavedData worldflow$loadData(Class<? extends WorldSavedData> clazz, String dataIdentifier) {
        WorldSavedData data = null;
        if (this.saveHandler != null) {
            try {
                File file1 = this.saveHandler.getMapFileFromName(dataIdentifier);
                if (file1 != null && file1.exists()) {
                    try {
                        data = clazz.getConstructor(String.class).newInstance(dataIdentifier);
                    } catch (Exception exception) {
                        throw new RuntimeException("Failed to instantiate " + clazz, exception);
                    }
                    try (FileInputStream in = new FileInputStream(file1)) {
                        NBTTagCompound nbttagcompound = CompressedStreamTools.readCompressed(in);
                        data.readFromNBT(nbttagcompound.getCompoundTag("data"));
                    }
                }
            } catch (Exception exception1) {
                exception1.printStackTrace();
            }
        }
        return data;
    }

    /**
     * @author WorldFlow
     * @reason per-key ConcurrentHashMap compute, no global monitor and no leak on exception
     */
    @Overwrite
    @Nullable
    public WorldSavedData getOrLoadData(Class<? extends WorldSavedData> clazz, String dataIdentifier) {
        WorldSavedData existing = this.loadedDataMap.get(dataIdentifier);
        if (existing != null) {
            return existing;
        }
        if (this.loadedDataMap instanceof ConcurrentHashMap) {
            CompletableFuture<WorldSavedData> mine = new CompletableFuture<>();
            CompletableFuture<WorldSavedData> previous = this.worldflow$loading.putIfAbsent(dataIdentifier, mine);
            if (previous != null) {
                try {
                    return previous.get(10L, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Throwable t) {
                    return this.loadedDataMap.get(dataIdentifier);
                }
            }
            try {
                existing = this.loadedDataMap.get(dataIdentifier);
                if (existing != null) {
                    mine.complete(existing);
                    return existing;
                }
                WorldSavedData loaded = this.worldflow$loadData(clazz, dataIdentifier);
                if (loaded != null) {
                    WorldSavedData raced = this.loadedDataMap.putIfAbsent(dataIdentifier, loaded);
                    if (raced != null) {
                        loaded = raced;
                    } else {
                        this.worldflow$addLoadedData(loaded);
                    }
                }
                mine.complete(loaded);
                return loaded;
            } catch (Throwable t) {
                mine.completeExceptionally(t);
                throw t instanceof RuntimeException ? (RuntimeException) t : new RuntimeException(t);
            } finally {
                this.worldflow$loading.remove(dataIdentifier, mine);
            }
        }
        synchronized (this.loadedDataMap) {
            existing = this.loadedDataMap.get(dataIdentifier);
            if (existing != null) return existing;
            WorldSavedData loaded = this.worldflow$loadData(clazz, dataIdentifier);
            if (loaded != null) {
                this.loadedDataMap.put(dataIdentifier, loaded);
                this.worldflow$addLoadedData(loaded);
            }
            return loaded;
        }
    }

    /**
     * @author WorldFlow
     * @reason concurrent map + copy-on-write list updates, exception-safe
     */
    @Overwrite
    public void setData(String dataIdentifier, WorldSavedData data) {
        WorldSavedData old = this.loadedDataMap.put(dataIdentifier, data);
        if (old != null && old != data) {
            this.loadedDataList.remove(old);
        }
        if (data != null) {
            this.worldflow$addLoadedData(data);
        }
    }

    /**
     * @author WorldFlow
     * @reason lock-free atomic id increment on ConcurrentHashMap
     */
    @Overwrite
    public int getUniqueDataId(String key) {
        final short[] updated = new short[1];
        if (this.idCounts instanceof ConcurrentHashMap) {
            this.idCounts.compute(key, (k, old) -> {
                short next = old == null ? 0 : (short) (old.shortValue() + 1);
                updated[0] = next;
                return next;
            });
        } else {
            synchronized (this.idCounts) {
                Short old = this.idCounts.get(key);
                short next = old == null ? 0 : (short) (old.shortValue() + 1);
                this.idCounts.put(key, next);
                updated[0] = next;
            }
        }
        short result = updated[0];
        if (this.saveHandler == null) {
            return result;
        }
        try {
            File file1 = this.saveHandler.getMapFileFromName("idcounts");
            if (file1 != null) {
                NBTTagCompound nbttagcompound = new NBTTagCompound();
                for (Map.Entry<String, Short> e : this.idCounts.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        nbttagcompound.setShort(e.getKey(), e.getValue().shortValue());
                    }
                }
                File tmp = new File(file1.getParentFile(), file1.getName() + ".tmp." + Thread.currentThread().getId());
                try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                    CompressedStreamTools.write(nbttagcompound, out);
                }
                try {
                    java.nio.file.Files.move(tmp.toPath(), file1.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (Throwable atomicFailed) {
                    java.nio.file.Files.move(tmp.toPath(), file1.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (Exception exception) {
            exception.printStackTrace();
        }
        return result;
    }
}
