package com.cleanroommc.worldflow.pipeline.compat;

import com.ferreusveritas.dynamictrees.blocks.BlockBranch;

/**
 * Per-thread storage for DynamicTrees' {@link BlockBranch#destroyMode} static scratch field.
 * Without isolation, concurrent {@code setRadius()} and {@code cleanupFrankentree()} calls
 * overwrite each other's mode and cause {@code BlockBranch.breakBlock()} to trigger
 * {@code sloppyBreak()}, stripping branches and leaves into thin radius-1 skeletons.
 */
public final class DynamicTreesDestroyMode {

    private static final ThreadLocal<BlockBranch.EnumDestroyMode> MODE =
            ThreadLocal.withInitial(() -> BlockBranch.EnumDestroyMode.SLOPPY);

    public static BlockBranch.EnumDestroyMode get() {
        BlockBranch.EnumDestroyMode mode = MODE.get();
        return mode != null ? mode : BlockBranch.EnumDestroyMode.SLOPPY;
    }

    public static void set(BlockBranch.EnumDestroyMode mode) {
        MODE.set(mode != null ? mode : BlockBranch.EnumDestroyMode.SLOPPY);
    }

    private DynamicTreesDestroyMode() {
    }
}
