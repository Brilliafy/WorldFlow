package com.cleanroommc.worldflow.pipeline.compat.srp;

import net.minecraft.util.math.BlockPos;

/**
 * Standalone ThreadLocal scratch for SRParasites mixins.
 */
public final class SrpScratch {
    public static final ThreadLocal<BlockPos.MutableBlockPos> MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
    public static final ThreadLocal<BlockPos.MutableBlockPos> MUTABLE_POS_2 =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private SrpScratch() {
    }
}
