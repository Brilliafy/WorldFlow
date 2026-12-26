package com.cleanroommc.worldflow.pipeline.compat.arachnid;

import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;

/**
 * Standalone ThreadLocal scratch and cached constants for Arachnid worldgen mixins.
 */
public final class ArachnidScratch {
    public static final ThreadLocal<BlockPos.MutableBlockPos> MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
    public static final ThreadLocal<BlockPos.MutableBlockPos> MUTABLE_POS_2 =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
    public static final EnumFacing[] FACINGS = EnumFacing.values();
    public static final IBlockState AIR = Blocks.AIR.getDefaultState();
    public static final IBlockState WEB = Blocks.WEB.getDefaultState();
    public static final IBlockState DIRT = Blocks.DIRT.getDefaultState();
    public static final IBlockState COARSE_DIRT = Blocks.DIRT.getStateFromMeta(1);
    public static final IBlockState RED_MUSHROOM = Blocks.RED_MUSHROOM.getDefaultState();
    public static final IBlockState BONE_BLOCK = Blocks.BONE_BLOCK.getDefaultState();

    private ArachnidScratch() {
    }
}
