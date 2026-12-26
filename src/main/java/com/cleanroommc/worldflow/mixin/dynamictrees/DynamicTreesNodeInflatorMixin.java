package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.ferreusveritas.dynamictrees.api.TreeHelper;
import com.ferreusveritas.dynamictrees.api.treedata.ITreePart;
import com.ferreusveritas.dynamictrees.blocks.BlockBranch;
import com.ferreusveritas.dynamictrees.systems.nodemappers.NodeInflator;
import com.ferreusveritas.dynamictrees.trees.Species;
import com.ferreusveritas.dynamictrees.util.SimpleVoxmap;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Eliminates 6x {@code pos.offset(dir)} {@link BlockPos} allocations per branch node inside
 * {@code NodeInflator.returnRun} by reusing a single {@link BlockPos.MutableBlockPos} and
 * avoiding {@code dPos.equals(this.last)} allocations.
 */
@Mixin(value = NodeInflator.class, remap = false)
public abstract class DynamicTreesNodeInflatorMixin {

    @Shadow private float radius;
    @Shadow private BlockPos last;
    @Shadow Species species;
    @Shadow SimpleVoxmap leafMap;

    @Unique
    private static final EnumFacing[] WORLDFLOW_FACINGS = EnumFacing.values();

    /**
     * @author WorldFlow
     * @reason Reuse MutableBlockPos for 6-neighbor probe instead of allocating 6 BlockPos per branch node.
     */
    @Overwrite
    public boolean returnRun(IBlockState blockState, World world, BlockPos pos, EnumFacing fromDir) {
        BlockBranch branch = TreeHelper.getBranch(blockState);
        if (branch != null) {
            float areaAccum = this.radius * this.radius;
            boolean isTwig = true;
            int px = pos.getX();
            int py = pos.getY();
            int pz = pos.getZ();
            int lx = this.last.getX();
            int ly = this.last.getY();
            int lz = this.last.getZ();
            BlockPos.MutableBlockPos dPos = new BlockPos.MutableBlockPos();
            EnumFacing[] facings = WORLDFLOW_FACINGS;
            for (int i = 0; i < 6; i++) {
                EnumFacing dir = facings[i];
                if (dir == fromDir) {
                    continue;
                }
                int nx = px + dir.getXOffset();
                int ny = py + dir.getYOffset();
                int nz = pz + dir.getZOffset();
                if (nx == lx && ny == ly && nz == lz) {
                    isTwig = false;
                    continue;
                }
                dPos.setPos(nx, ny, nz);
                IBlockState deltaBlockState = world.getBlockState(dPos);
                ITreePart treepart = TreeHelper.getTreePart(deltaBlockState);
                if (!branch.isSameTree(treepart)) {
                    continue;
                }
                int branchRadius = treepart.getRadius(deltaBlockState);
                areaAccum += (float) (branchRadius * branchRadius);
            }
            if (isTwig) {
                if (this.leafMap != null) {
                    this.leafMap.setVoxel(pos, (byte) 16);
                    SimpleVoxmap leafCluster = this.species.getLeavesProperties().getCellKit().getLeafCluster();
                    this.leafMap.blitMax(pos, leafCluster);
                }
            } else {
                this.radius = (float) Math.sqrt(areaAccum)
                        + this.species.getTapering() * this.species.getWorldGenTaperingFactor();
                int maxRadius = this.species.maxBranchRadius();
                if (this.radius > (float) maxRadius) {
                    this.radius = maxRadius;
                }
                float secondaryThickness = this.species.getFamily().getSecondaryThickness();
                if (this.radius < secondaryThickness) {
                    this.radius = secondaryThickness;
                }
                branch.setRadius(world, pos, (int) Math.floor(this.radius), null);
                if (this.leafMap != null) {
                    this.leafMap.setVoxel(pos, (byte) 32);
                }
            }
            this.last = pos;
        }
        return false;
    }
}
