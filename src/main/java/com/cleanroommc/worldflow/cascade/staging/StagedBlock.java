package com.cleanroommc.worldflow.cascade.staging;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;

import javax.annotation.Nullable;

public class StagedBlock {
    public final int x;
    public final int y;
    public final int z;
    public final IBlockState state;
    @Nullable
    public final NBTTagCompound tileEntityNbt;
    public final int sourceChunkX;
    public final int sourceChunkZ;
    public final long writeSeq;
    /** Canonical request order of the source chunk (older order commits first). */
    public final long sourceOrder;

    public StagedBlock(int x, int y, int z, IBlockState state, @Nullable NBTTagCompound tileEntityNbt) {
        this(x, y, z, state, tileEntityNbt, (x >> 4), (z >> 4), 0L, 0L);
    }

    public StagedBlock(int x, int y, int z, IBlockState state, @Nullable NBTTagCompound tileEntityNbt,
            int sourceChunkX, int sourceChunkZ) {
        this(x, y, z, state, tileEntityNbt, sourceChunkX, sourceChunkZ, 0L, 0L);
    }

    public StagedBlock(int x, int y, int z, IBlockState state, @Nullable NBTTagCompound tileEntityNbt,
            int sourceChunkX, int sourceChunkZ, long writeSeq) {
        this(x, y, z, state, tileEntityNbt, sourceChunkX, sourceChunkZ, writeSeq, 0L);
    }

    public StagedBlock(int x, int y, int z, IBlockState state, @Nullable NBTTagCompound tileEntityNbt,
            int sourceChunkX, int sourceChunkZ, long writeSeq, long sourceOrder) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.state = state;
        this.tileEntityNbt = tileEntityNbt;
        this.sourceChunkX = sourceChunkX;
        this.sourceChunkZ = sourceChunkZ;
        this.writeSeq = writeSeq;
        this.sourceOrder = sourceOrder;
    }

    public BlockPos getPos() {
        return new BlockPos(this.x, this.y, this.z);
    }

    public NBTTagCompound writeToNBT() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setInteger("x", this.x);
        tag.setInteger("y", this.y);
        tag.setInteger("z", this.z);

        ResourceLocation blockId = Block.REGISTRY.getNameForObject(this.state.getBlock());
        tag.setString("b", blockId != null ? blockId.toString() : "minecraft:air");
        tag.setInteger("m", this.state.getBlock().getMetaFromState(this.state));
        tag.setInteger("sx", this.sourceChunkX);
        tag.setInteger("sz", this.sourceChunkZ);
        tag.setLong("sq", this.writeSeq);
        tag.setLong("so", this.sourceOrder);

        if (this.tileEntityNbt != null) {
            tag.setTag("te", this.tileEntityNbt.copy());
        }
        return tag;
    }

    @Nullable
    public static StagedBlock readFromNBT(NBTTagCompound tag) {
        int x = tag.getInteger("x");
        int y = tag.getInteger("y");
        int z = tag.getInteger("z");

        String blockName = tag.getString("b");
        Block block = Block.REGISTRY.getObject(new ResourceLocation(blockName));
        if (block == null) return null;

        int meta = tag.getInteger("m");
        IBlockState state = block.getStateFromMeta(meta);

        NBTTagCompound teNbt = tag.hasKey("te") ? tag.getCompoundTag("te") : null;
        int sx = tag.hasKey("sx") ? tag.getInteger("sx") : (x >> 4);
        int sz = tag.hasKey("sz") ? tag.getInteger("sz") : (z >> 4);
        long sq = tag.hasKey("sq") ? tag.getLong("sq") : 0L;
        long so = tag.hasKey("so") ? tag.getLong("so") : 0L;
        return new StagedBlock(x, y, z, state, teNbt, sx, sz, sq, so);
    }
}
