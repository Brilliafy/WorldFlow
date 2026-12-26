package com.cleanroommc.worldflow.mixin.compat;

import com.google.common.collect.Multimaps;
import com.google.common.collect.SetMultimap;
import ivorius.reccomplex.world.gen.feature.WorldStructureGenerationData;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.storage.WorldSavedData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Recurrent Complex saves this data on the server thread while structure-gen workers
 * mutate it. Concurrent backing collections make iteration weakly consistent, and
 * {@code removeEntry} removes only the entry's rasterized chunk/structure keys instead
 * of linearly scanning every entry in the world.
 */
@Mixin(value = WorldStructureGenerationData.class, remap = false)
@SuppressWarnings({"rawtypes", "unchecked"})
public abstract class RCSavedDataMixin extends WorldSavedData {

    protected RCSavedDataMixin(String name) {
        super(name);
    }

    @Shadow @Final @Mutable protected Set<ChunkPos> checkedChunks;
    @Shadow @Final @Mutable protected Set<ChunkPos> checkedChunksFinal;
    @Shadow @Final @Mutable protected Map<UUID, WorldStructureGenerationData.Entry> entryMap;
    @Shadow @Final @Mutable protected SetMultimap<ChunkPos, WorldStructureGenerationData.Entry> chunkMap;
    @Shadow @Final @Mutable protected SetMultimap<String, WorldStructureGenerationData.StructureEntry> instanceMap;

    @Inject(method = "<init>(Ljava/lang/String;)V", at = @At("RETURN"), remap = false)
    private void worldflow$concurrentCollections(CallbackInfo ci) {
        this.checkedChunks = ConcurrentHashMap.newKeySet();
        this.checkedChunksFinal = ConcurrentHashMap.newKeySet();
        this.entryMap = new ConcurrentHashMap<>();
        this.chunkMap = Multimaps.newSetMultimap(new ConcurrentHashMap<>(), ConcurrentHashMap::newKeySet);
        this.instanceMap = Multimaps.newSetMultimap(new ConcurrentHashMap<>(), ConcurrentHashMap::newKeySet);
    }

    /**
     * @author WorldFlow
     * @reason Remove entry via rasterized keys O(entryChunks) instead of O(totalEntries * chunks).
     */
    @Overwrite
    public WorldStructureGenerationData.Entry removeEntry(UUID id) {
        WorldStructureGenerationData.Entry entry = this.entryMap.remove(id);
        if (entry != null) {
            Set<ChunkPos> rasterized = entry.rasterize();
            if (rasterized != null) {
                for (ChunkPos pos : rasterized) {
                    this.chunkMap.remove(pos, entry);
                }
            }
            if (entry instanceof WorldStructureGenerationData.StructureEntry) {
                WorldStructureGenerationData.StructureEntry se = (WorldStructureGenerationData.StructureEntry) entry;
                this.instanceMap.remove(se.getStructureID(), se);
            }
            this.markDirty();
        }
        return entry;
    }
}
