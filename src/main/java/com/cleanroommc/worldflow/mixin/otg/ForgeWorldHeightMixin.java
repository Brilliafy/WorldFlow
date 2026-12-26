package com.cleanroommc.worldflow.mixin.otg;

import com.pg85.otg.forge.world.ForgeWorld;
import com.cleanroommc.worldflow.pipeline.ProtoChunk;
import com.pg85.otg.util.ChunkCoordinate;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.Chunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Zero-allocation rewrite of OTG's height scan.
 *
 * <p>The original allocates a ForgeMaterialData for every block in a column and dereferences it
 * several times. Resource spawning calls this hundreds of times per chunk, which measured as
 * ~99ms/chunk in structure-dense areas (processResourcesAfterBo4s). This version works directly
 * on IBlockState/Material so no objects are created per block.</p>
 */
@Mixin(value = ForgeWorld.class, remap = false)
public abstract class ForgeWorldHeightMixin {

    @Shadow
    public abstract int getHeightCap();

    @Overwrite(remap = false)
    public int getHighestBlockYAt(int x, int z, boolean findSolid, boolean findLiquid, boolean ignoreLiquid,
                                  boolean ignoreSnow, boolean ignoreLeaves, ChunkCoordinate chunkBeingPopulated) {
        ForgeWorld self = (ForgeWorld) (Object) this;
        com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.GenerationWorkerContext ctx =
                com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getContext();
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        ProtoChunk proto = ctx != null ? ctx.lookup(net.minecraft.util.math.ChunkPos.asLong(chunkX, chunkZ)) : null;
        Chunk chunk = null;
        if (chunkBeingPopulated != null && com.pg85.otg.OTG.IsInAreaBeingPopulated(x, z, chunkBeingPopulated)) {
            if (ctx != null) {
                chunk = proto != null ? proto.getChunk()
                        : com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getChunk(self.getWorld(), chunkX, chunkZ);
            }
            if (chunk == null) {
                chunk = self.getChunkGenerator().getChunk(x, z);
            }
        }
        if (chunk == null && chunkBeingPopulated == null) {
            if (ctx != null) {
                chunk = proto != null ? proto.getChunk()
                        : com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getChunk(self.getWorld(), chunkX, chunkZ);
            }
            if (chunk == null) {
                if (self.getWorld().getChunkProvider().getLoadedChunk(chunkX, chunkZ) != null) {
                    chunk = self.getChunkGenerator().getChunk(x, z);
                } else {
                    return self.getChunkGenerator().getHighestBlockYInUnloadedChunk(x, z, findSolid, findLiquid, ignoreLiquid, ignoreSnow);
                }
            }
        }
        if (chunk == null) {
            return -1;
        }

        int internalX = x & 0xF;
        int internalZ = z & 0xF;
        boolean protoFast = proto != null && !(proto.getChunk() instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) proto.getChunk()).worldflow$isPublished());
        java.util.concurrent.locks.ReentrantLock lock = protoFast ? null : chunkLock(chunk);
        if (lock != null) lock.lock();
        int result = -1;
        int heightMapy;
        boolean incorrectHeightMap = false;
        try {
            heightMapy = protoFast ? proto.getHeightValueFast(internalX, internalZ) : chunk.getHeightValue(internalX, internalZ);
            while (heightMapy < self.getHeightCap()
                    && getBlockStateFastOrLocked(proto, protoFast, chunk, internalX, heightMapy, internalZ).getMaterial().blocksLight()) {
                heightMapy++;
                incorrectHeightMap = true;
            }
            for (int i = heightMapy; i >= 0; i--) {
                IBlockState blockState = getBlockStateFastOrLocked(proto, protoFast, chunk, internalX, i, internalZ);
                Block block = blockState.getBlock();
                Material material = blockState.getMaterial();
                boolean isLiquid = material.isLiquid();
                boolean leaves = block == Blocks.LEAVES || block == Blocks.LEAVES2;
                boolean isLog = block == Blocks.LOG || block == Blocks.LOG2;
                boolean isSolid = (material.isSolid() && (!ignoreLeaves || !isLog))
                        || (!ignoreLeaves && leaves)
                        || (!ignoreSnow && block == Blocks.SNOW_LAYER);
                if (!(ignoreLiquid && isLiquid)) {
                    if ((findSolid && isSolid) || (findLiquid && isLiquid)) {
                        result = i;
                        break;
                    }
                    if ((findSolid && isLiquid) || (findLiquid && isSolid)) {
                        result = -1;
                        break;
                    }
                }
            }
        } finally {
            if (lock != null) lock.unlock();
        }
        if (incorrectHeightMap && ctx == null) {
            self.getWorld().checkLight(new BlockPos(x, heightMapy, z));
        }
        return result;
    }

    @org.spongepowered.asm.mixin.Unique
    private static IBlockState getBlockStateFastOrLocked(ProtoChunk proto, boolean protoFast, Chunk chunk,
            int localX, int y, int localZ) {
        if (protoFast) {
            return proto.getBlockStateFast((chunk.x << 4) + localX, y, (chunk.z << 4) + localZ);
        }
        return chunk.getBlockState(localX, y, localZ);
    }

    @org.spongepowered.asm.mixin.Unique
    private static java.util.concurrent.locks.ReentrantLock chunkLock(Chunk chunk) {
        if (chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) {
            return ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$chunkLock();
        }
        return null;
    }

    @Overwrite(remap = false)
    public int getHeightMapHeight(int x, int z, ChunkCoordinate chunkBeingPopulated) {
        ForgeWorld self = (ForgeWorld) (Object) this;
        com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.GenerationWorkerContext ctx =
                com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getContext();
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        ProtoChunk proto = ctx != null ? ctx.lookup(net.minecraft.util.math.ChunkPos.asLong(chunkX, chunkZ)) : null;
        Chunk chunk = null;
        if (chunkBeingPopulated != null && com.pg85.otg.OTG.IsInAreaBeingPopulated(x, z, chunkBeingPopulated)) {
            if (ctx != null) {
                chunk = proto != null ? proto.getChunk()
                        : com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getChunk(self.getWorld(), chunkX, chunkZ);
            }
            if (chunk == null) {
                chunk = self.getChunkGenerator().getChunk(x, z);
            }
        }
        if (chunk == null && chunkBeingPopulated == null) {
            if (ctx != null) {
                chunk = proto != null ? proto.getChunk()
                        : com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getChunk(self.getWorld(), chunkX, chunkZ);
            }
            if (chunk == null) {
                if (self.getWorld().getChunkProvider().getLoadedChunk(chunkX, chunkZ) != null) {
                    chunk = self.getChunkGenerator().getChunk(x, z);
                } else {
                    return -1;
                }
            }
        }
        if (chunk == null) {
            return -1;
        }
        int internalX = x & 0xF;
        int internalZ = z & 0xF;
        boolean protoFast = proto != null && !(proto.getChunk() instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) proto.getChunk()).worldflow$isPublished());
        java.util.concurrent.locks.ReentrantLock lock = protoFast ? null : chunkLock(chunk);
        if (lock != null) lock.lock();
        int heightMapy;
        boolean incorrectHeightMap = false;
        try {
            heightMapy = protoFast ? proto.getHeightValueFast(internalX, internalZ) : chunk.getHeightValue(internalX, internalZ);
            while (heightMapy < self.getHeightCap()
                    && getBlockStateFastOrLocked(proto, protoFast, chunk, internalX, heightMapy, internalZ).getMaterial().blocksLight()) {
                heightMapy++;
                incorrectHeightMap = true;
            }
        } finally {
            if (lock != null) lock.unlock();
        }
        if (incorrectHeightMap && ctx == null) {
            self.getWorld().checkLight(new BlockPos(x, heightMapy, z));
        }
        return heightMapy;
    }
}
