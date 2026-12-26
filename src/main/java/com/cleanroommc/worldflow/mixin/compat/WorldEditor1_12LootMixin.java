package com.cleanroommc.worldflow.mixin.compat;

import com.github.fnar.minecraft.WorldEditor1_12;
import com.github.fnar.minecraft.block.BlockMapper1_12;
import com.github.fnar.minecraft.block.BlockType;
import com.github.fnar.minecraft.block.CouldNotMapBlockException;
import com.github.fnar.minecraft.block.SingleBlockBrush;
import com.github.fnar.minecraft.world.BlockPosMapper1_12;
import greymerk.roguelike.worldgen.Coord;
import greymerk.roguelike.worldgen.WorldEditor;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Guards {@code setLootTable} against missing chest TEs and eliminates the ~9x redundant
 * {@code world.getBlockState}, 7x {@code BlockMapper1_12.map}, ~10x {@code BlockPos},
 * {@code ArrayList}, and {@code Stream} churn inside {@code WorldEditor1_12.setBlock}.
 */
@Mixin(value = WorldEditor1_12.class, remap = false)
public abstract class WorldEditor1_12LootMixin {

    @Shadow @Final private World world;
    @Shadow @Final private Map<BlockType, Integer> stats;

    @Shadow
    private void setColorIfBed(Coord coord, SingleBlockBrush singleBlockBrush) {
        throw new AssertionError();
    }

    @Unique
    private static volatile Set<Block> worldflow$irreplaceableBlocks;

    @Unique
    private static Set<Block> worldflow$getIrreplaceableBlocks() {
        Set<Block> set = worldflow$irreplaceableBlocks;
        if (set == null) {
            Set<Block> built = Collections.newSetFromMap(new IdentityHashMap<Block, Boolean>(16));
            BlockType[] types = new BlockType[]{
                    BlockType.BED, BlockType.BEDROCK, BlockType.CHEST,
                    BlockType.END_PORTAL, BlockType.END_PORTAL_FRAME,
                    BlockType.SPAWNER, BlockType.TRAPPED_CHEST
            };
            for (BlockType bt : types) {
                try {
                    built.add(BlockMapper1_12.map(bt.getBrush()).getBlock());
                } catch (CouldNotMapBlockException ignored) {
                }
            }
            worldflow$irreplaceableBlocks = built;
            set = built;
        }
        return set;
    }

    /**
     * @author WorldFlow
     * @reason Single BlockPos + single getBlockState + cached identity Block Set (~8-10x faster).
     */
    @Overwrite
    public boolean setBlock(Coord coord, SingleBlockBrush singleBlockBrush, boolean fillAir, boolean replaceSolid) {
        BlockPos bp = BlockPosMapper1_12.map(coord);
        IBlockState existing = this.world.getBlockState(bp);
        Block existingBlock = existing.getBlock();
        if (worldflow$getIrreplaceableBlocks().contains(existingBlock)) {
            return false;
        }
        if (!fillAir && existingBlock.isAir(existing, this.world, bp)) {
            return false;
        }
        if (!replaceSolid && existing.getMaterial().isSolid()) {
            return false;
        }
        IBlockState state;
        try {
            state = BlockMapper1_12.map(singleBlockBrush);
        } catch (CouldNotMapBlockException e) {
            org.apache.logging.log4j.LogManager.getLogger("roguelike").info(e);
            return false;
        }
        this.world.setBlockState(bp, state, 2);
        this.setColorIfBed(coord, singleBlockBrush);
        BlockType blockType = singleBlockBrush.getBlockType();
        if (blockType != null) {
            this.stats.merge(blockType, 1, Integer::sum);
        }
        return true;
    }

    @Inject(method = "setLootTable", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$safeLootTable(Coord coord, String lootTable, CallbackInfo ci) {
        TileEntity te = ((WorldEditor1_12) (Object) this).getTileEntity(coord);
        if (te != null) {
            return;
        }
        BlockPos pos = BlockPosMapper1_12.map(coord);
        IBlockState state = this.world.getBlockState(pos);
        if (state == null || !state.getBlock().hasTileEntity(state)) {
            this.world.setBlockState(pos, Blocks.CHEST.getDefaultState(), 3);
        }
        te = this.world.getTileEntity(pos);
        if (te instanceof TileEntityChest) {
            ((TileEntityChest) te).setLootTable(new ResourceLocation(lootTable), ((WorldEditor) (Object) this).getSeed(coord));
        }
        ci.cancel();
    }
}
