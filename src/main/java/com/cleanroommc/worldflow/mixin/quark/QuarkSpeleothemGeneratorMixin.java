package com.cleanroommc.worldflow.mixin.quark;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import vazkii.quark.world.block.BlockSpeleothem;
import vazkii.quark.world.world.SpeleothemGenerator;

import java.util.Random;

/**
 * Eliminates per-step {@code BlockPos} allocations during Quark speleothem vertical scans
 * (especially in Nether where {@code off = -1000}) and caches {@code EnumSize.values()}.
 */
@Mixin(value = SpeleothemGenerator.class, remap = false)
public abstract class QuarkSpeleothemGeneratorMixin {

    @Unique
    private static final BlockSpeleothem.EnumSize[] WORLDFLOW_SIZES = BlockSpeleothem.EnumSize.values();

    @Shadow
    private Block getSpeleothemType(IBlockState state) {
        throw new AssertionError();
    }

    /**
     * @author WorldFlow
     * @reason Use MutableBlockPos for vertical scan and cached EnumSize array.
     */
    @Overwrite
    private boolean findAndPlaceSpeleothem(Random random, World world, BlockPos pos) {
        if (!world.isAirBlock(pos)) {
            return false;
        }
        int off = world.provider.isNether() ? -1000 : 0;
        boolean up = random.nextBoolean();
        int dy = up ? 1 : -1;
        if (!up && world.canSeeSky(pos)) {
            return false;
        }
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos(pos.getX(), pos.getY(), pos.getZ());
        IBlockState stateAt;
        do {
            mpos.setPos(mpos.getX(), mpos.getY() + dy, mpos.getZ());
            stateAt = world.getBlockState(mpos);
        } while (mpos.getY() > 4 && mpos.getY() < 200 && !stateAt.isFullBlock() && ++off < 10);
        Block type = this.getSpeleothemType(stateAt);
        this.placeSpeleothem(random, world, mpos, type, !up);
        return true;
    }

    /**
     * @author WorldFlow
     * @reason Reuse cached EnumSize array and MutableBlockPos while placing speleothem segments.
     */
    @Overwrite
    private void placeSpeleothem(Random random, World world, BlockPos pos, Block type, boolean up) {
        if (type == null) {
            return;
        }
        int dy = up ? 1 : -1;
        int size = random.nextInt(3) == 0 ? 2 : 3;
        if (!up && random.nextInt(20) == 0) {
            size = 1;
        }
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos(pos.getX(), pos.getY(), pos.getZ());
        for (int i = 0; i < size; i++) {
            mpos.setPos(mpos.getX(), mpos.getY() + dy, mpos.getZ());
            if (!world.isAirBlock(mpos)) {
                return;
            }
            BlockSpeleothem.EnumSize sizeType = WORLDFLOW_SIZES[size - i - 1];
            IBlockState targetBlock = type.getDefaultState().withProperty(BlockSpeleothem.SIZE, sizeType);
            world.setBlockState(mpos.toImmutable(), targetBlock);
        }
    }
}
