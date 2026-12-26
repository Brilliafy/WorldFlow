package com.cleanroommc.worldflow.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkPrimer;
import net.minecraft.world.gen.structure.MapGenStructure;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import net.minecraft.world.gen.structure.MapGenStructureData;
import net.minecraft.world.gen.structure.MapGenStructureIO;
import net.minecraft.world.gen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.ArrayList;
import java.util.Random;

/**
 * Vanilla MapGenStructure synchronizes both structure generation and recursive
 * generation on the shared generator object. The structure map/data are now
 * concurrent snapshots, and the 4-phase scheduler guarantees disjoint 3x3
 * population windows, so these monitors are no longer needed.
 */
@Mixin(MapGenStructure.class)
public abstract class MapGenStructureLocklessMixin {

    @Shadow protected Long2ObjectMap<StructureStart> structureMap;
    @Shadow protected abstract boolean canSpawnStructureAtCoords(int chunkX, int chunkZ);
    @Shadow protected abstract StructureStart getStructureStart(int chunkX, int chunkZ);
    @Shadow(remap = false)
    private void func_143026_a(int chunkX, int chunkZ, StructureStart start) { throw new AssertionError(); }

    @Shadow
    private MapGenStructureData structureData;

    @Shadow
    public abstract String getStructureName();

    @org.spongepowered.asm.mixin.Unique
    private volatile boolean worldflow$structureDataInitialized;

    @Overwrite
    protected void recursiveGenerate(World worldIn, int chunkX, int chunkZ, int originalX, int originalZ, ChunkPrimer primer) {
        this.worldflow$initStructureDataOnce(worldIn);
        long key = ChunkPos.asLong(chunkX, chunkZ);
        if (this.structureMap.containsKey(key)) {
            return;
        }
        ((MapGenBaseAccessor) (Object) this).worldflow$getRand().nextInt();
        try {
            if (this.canSpawnStructureAtCoords(chunkX, chunkZ)) {
                StructureStart start = this.getStructureStart(chunkX, chunkZ);
                this.structureMap.put(key, start);
                if (start.isSizeableStructure()) {
                    // Never serialize structure NBT on a base/feature worker.
                    com.cleanroommc.worldflow.pipeline.structure.StructureNbtStager.stage(
                            ((MapGenStructureAccessor) (Object) this).worldflow$getStructureData(),
                            start, chunkX, chunkZ);
                }
            }
        } catch (Throwable t) {
            throw new RuntimeException("Exception preparing structure feature at " + chunkX + "," + chunkZ, t);
        }
    }

    @Overwrite
    protected void initializeStructureData(World worldIn) {
        this.worldflow$initStructureDataOnce(worldIn);
    }

    @org.spongepowered.asm.mixin.Unique
    private void worldflow$initStructureDataOnce(World worldIn) {
        if (this.worldflow$structureDataInitialized || worldIn == null) {
            return;
        }
        synchronized (this) {
            if (this.worldflow$structureDataInitialized) {
                return;
            }
            if (this.structureData == null) {
                MapGenStructureData data = (MapGenStructureData) worldIn.getPerWorldStorage()
                        .getOrLoadData(MapGenStructureData.class, this.getStructureName());
                if (data == null) {
                    data = new MapGenStructureData(this.getStructureName());
                    worldIn.getPerWorldStorage().setData(this.getStructureName(), data);
                } else {
                    NBTTagCompound tag = data.getTagCompound();
                    for (String key : tag.getKeySet()) {
                        NBTBase base = tag.getTag(key);
                        if (base.getId() == 10) {
                            NBTTagCompound child = (NBTTagCompound) base;
                            if (child.hasKey("ChunkX") && child.hasKey("ChunkZ")) {
                                int cx = child.getInteger("ChunkX");
                                int cz = child.getInteger("ChunkZ");
                                StructureStart start = MapGenStructureIO.getStructureStart(child, worldIn);
                                if (start != null) {
                                    this.structureMap.put(ChunkPos.asLong(cx, cz), start);
                                }
                            }
                        }
                    }
                }
                this.structureData = data;
            }
            this.worldflow$structureDataInitialized = true;
        }
    }
}
