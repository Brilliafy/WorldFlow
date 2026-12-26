package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.cleanroommc.worldflow.debug.DtForensics;
import com.cleanroommc.worldflow.pipeline.compat.DynamicTreesDestroyMode;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import com.ferreusveritas.dynamictrees.blocks.BlockBranch;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Redirects every read/write of the shared static {@link BlockBranch#destroyMode} field
 * in {@code BlockBranch}, {@code BlockBranchBasic}, and {@code JoCode} to a per-thread
 * {@link DynamicTreesDestroyMode} slot so concurrent tree generation cannot race into
 * {@code sloppyBreak()} and leave bare radius-1 skeletons.
 */
@Mixin(targets = {
        "com.ferreusveritas.dynamictrees.blocks.BlockBranch",
        "com.ferreusveritas.dynamictrees.blocks.BlockBranchBasic",
        "com.ferreusveritas.dynamictrees.worldgen.JoCode"
}, remap = false)
public abstract class DynamicTreesBlockBranchMixin {

    @Redirect(
            method = {
                    "destroyBranchFromNode",
                    "setBlockStateIgnored",
                    "breakDeliberate",
                    "setRadius",
                    "cleanupFrankentree"
            },
            at = @At(
                    value = "FIELD",
                    target = "Lcom/ferreusveritas/dynamictrees/blocks/BlockBranch;destroyMode:Lcom/ferreusveritas/dynamictrees/blocks/BlockBranch$EnumDestroyMode;",
                    opcode = Opcodes.PUTSTATIC
            ),
            require = 0,
            remap = false)
    private void worldflow$setDestroyMode(BlockBranch.EnumDestroyMode mode) {
        DynamicTreesDestroyMode.set(mode);
    }

    @Redirect(
            method = "lambda$destroyBranchFromNode$0",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/ferreusveritas/dynamictrees/blocks/BlockBranch;destroyMode:Lcom/ferreusveritas/dynamictrees/blocks/BlockBranch$EnumDestroyMode;",
                    opcode = Opcodes.PUTSTATIC
            ),
            require = 0,
            remap = false)
    private static void worldflow$setDestroyModeStatic(BlockBranch.EnumDestroyMode mode) {
        DynamicTreesDestroyMode.set(mode);
    }

    @Redirect(
            method = "func_180663_b",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/ferreusveritas/dynamictrees/blocks/BlockBranch;destroyMode:Lcom/ferreusveritas/dynamictrees/blocks/BlockBranch$EnumDestroyMode;",
                    opcode = Opcodes.GETSTATIC
            ),
            require = 0,
            remap = false)
    private BlockBranch.EnumDestroyMode worldflow$getDestroyMode() {
        return DynamicTreesDestroyMode.get();
    }

    @Inject(method = "func_180663_b", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void worldflow$guardSloppyBreakOnWorker(World world, BlockPos pos, IBlockState state, CallbackInfo ci) {
        if (world == null || world.isRemote) {
            return;
        }
        if (ThreadLocalWorldView.isGenerating()
                && DynamicTreesDestroyMode.get() == BlockBranch.EnumDestroyMode.SLOPPY) {
            // Worldgen overwrites (e.g. OTG structures/trees) must never trigger SLOPPY
            // branch cascades or spawn EntityFallingTree items off the main server thread.
            DtForensics.DT_SLOPPY_BREAK_SUPPRESSED.incrementAndGet();
            ci.cancel();
        }
    }
}
