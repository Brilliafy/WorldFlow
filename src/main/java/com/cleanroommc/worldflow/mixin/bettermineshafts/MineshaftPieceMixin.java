package com.cleanroommc.worldflow.mixin.bettermineshafts;

import com.cleanroommc.worldflow.pipeline.compat.bettermineshafts.BetterMineshaftsScratch;

import com.yungnickyoung.minecraft.bettermineshafts.world.generator.MineshaftVariantSettings;
import com.yungnickyoung.minecraft.bettermineshafts.world.generator.pieces.MineshaftPiece;
import net.minecraft.block.Block;
import net.minecraft.block.state.BlockFaceShape;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import net.minecraft.world.gen.structure.StructureComponent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Random;

/**
 * Eliminates per-voxel BlockPos allocations and repeated withProperty() calls in MineshaftPiece,
 * and fixes the upstream addVines getZOffset()/getXOffset() typo on E/W walls.
 */
@Mixin(value = MineshaftPiece.class, remap = false)
public abstract class MineshaftPieceMixin extends StructureComponent {

    @Shadow protected MineshaftVariantSettings settings;

    /**
     * @author WorldFlow
     * @reason Reuse MutableBlockPos, hoist vine IBlockState, and fix upstream E/W getXOffset() typo.
     */
    @Overwrite
    protected void addVines(World world, StructureBoundingBox boundingBox, EnumFacing facing, Random random,
                            float chance, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        EnumFacing dir = facing.getAxis() == EnumFacing.Axis.X ? facing : facing.getOpposite();
        EnumFacing opp = dir.getOpposite();
        IBlockState vineState = BetterMineshaftsScratch.vineStateFor(dir);
        int fx = facing.getXOffset();
        int fz = facing.getZOffset();
        int dx = dir.getXOffset();
        int dz = dir.getZOffset();
        BlockPos.MutableBlockPos mpos = BetterMineshaftsScratch.MUTABLE_POS.get();
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (this.getBlockStateFromPos(world, x, y, z, boundingBox).getBlock() != Blocks.AIR) continue;
                    mpos.setPos(x + dx, y, z + dz);
                    if (this.getBlockStateFromPos(world, x + fx, y, z + fz, boundingBox).getBlockFaceShape(world, mpos, opp) != BlockFaceShape.SOLID) continue;
                    if (random.nextFloat() < chance) {
                        this.setBlockState(world, vineState, x, y, z, boundingBox);
                    }
                }
            }
        }
    }

    /**
     * @author WorldFlow
     * @reason Reuse MutableBlockPos and cached IBlockState constants in addBiomeDecorations.
     */
    @Overwrite
    protected void addBiomeDecorations(World world, StructureBoundingBox box, Random random,
                                       int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        MineshaftVariantSettings s = this.settings;
        float snowChance = s.snowChance;
        float cactusChance = s.cactusChance;
        float deadBushChance = s.deadBushChance;
        float mushroomChance = s.mushroomChance;
        float halfMushroom = mushroomChance * 0.5f;
        if (snowChance <= 0.0f && cactusChance <= 0.0f && deadBushChance <= 0.0f && mushroomChance <= 0.0f) {
            return;
        }
        IBlockState air = BetterMineshaftsScratch.AIR;
        BlockPos.MutableBlockPos mpos = BetterMineshaftsScratch.MUTABLE_POS.get();
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    IBlockState state = this.getBlockStateFromPos(world, x, y, z, box);
                    if (state != air) continue;
                    IBlockState stateBelow = this.getBlockStateFromPos(world, x, y - 1, z, box);
                    Block blockBelow = stateBelow.getBlock();
                    if (snowChance > 0.0f && random.nextFloat() < snowChance
                            && blockBelow != Blocks.ICE && blockBelow != Blocks.PACKED_ICE && blockBelow != Blocks.FROSTED_ICE) {
                        mpos.setPos(this.getXWithOffset(x, z), this.getYWithOffset(y) - 1, this.getZWithOffset(x, z));
                        if (stateBelow.isSideSolid(world, mpos, EnumFacing.UP)) {
                            this.setBlockState(world, random.nextBoolean() ? BetterMineshaftsScratch.SNOW_1 : BetterMineshaftsScratch.SNOW_2, x, y, z, box);
                        }
                    }
                    if (cactusChance > 0.0f && random.nextFloat() < cactusChance && blockBelow == Blocks.SAND) {
                        this.setBlockState(world, BetterMineshaftsScratch.CACTUS_0, x, y, z, box);
                        if (random.nextFloat() < 0.5f && this.getBlockStateFromPos(world, x, y + 1, z, box) == air) {
                            this.setBlockState(world, BetterMineshaftsScratch.CACTUS_0, x, y + 1, z, box);
                        }
                    }
                    if (deadBushChance > 0.0f && random.nextFloat() < deadBushChance
                            && (blockBelow == Blocks.SAND || blockBelow == Blocks.STAINED_HARDENED_CLAY || blockBelow == Blocks.HARDENED_CLAY || blockBelow == Blocks.DIRT)) {
                        this.setBlockState(world, BetterMineshaftsScratch.DEAD_BUSH, x, y, z, box);
                    }
                    if (mushroomChance > 0.0f && (blockBelow == Blocks.MYCELIUM || blockBelow == Blocks.DIRT)) {
                        float r = random.nextFloat();
                        if (r < halfMushroom) {
                            this.setBlockState(world, BetterMineshaftsScratch.BROWN_MUSHROOM, x, y, z, box);
                        } else if (r < mushroomChance) {
                            this.setBlockState(world, BetterMineshaftsScratch.RED_MUSHROOM, x, y, z, box);
                        }
                    }
                }
            }
        }
    }

    /**
     * @author WorldFlow
     * @reason Reuse ThreadLocal MutableBlockPos instead of allocating BlockPos per voxel.
     */
    @Overwrite
    protected IBlockState getBlockStateFromPosFixed(World world, int x, int y, int z, StructureBoundingBox blockBox) {
        BlockPos.MutableBlockPos mpos = BetterMineshaftsScratch.MUTABLE_POS.get();
        mpos.setPos(this.getXWithOffset(x, z), this.getYWithOffset(y), this.getZWithOffset(x, z));
        return !blockBox.isVecInside(mpos) ? null : world.getBlockState(mpos);
    }
}
