package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.cleanroommc.worldflow.debug.DtForensics;
import com.cleanroommc.worldflow.pipeline.compat.DynamicTreesDestroyMode;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import com.ferreusveritas.dynamictrees.api.TreeHelper;
import com.ferreusveritas.dynamictrees.api.network.MapSignal;
import com.ferreusveritas.dynamictrees.api.treedata.ILeavesProperties;
import com.ferreusveritas.dynamictrees.blocks.BlockBranch;
import com.ferreusveritas.dynamictrees.trees.Species;
import com.ferreusveritas.dynamictrees.util.SafeChunkBounds;
import com.ferreusveritas.dynamictrees.worldgen.JoCode;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Isolates {@link JoCode}'s mutable {@code facingMap}, {@code unfacingMap}, and static
 * {@code secondChanceRegen} fields per worker thread so cached JoCodes can execute
 * concurrently without corrupting branch rotations across trees.
 * Also captures full lifecycle forensics in {@code dt-forensics.tsv} for anomalies
 * and a small control sample.
 */
@Mixin(value = JoCode.class, remap = false)
public abstract class DynamicTreesJoCodeMixin {

    @Shadow
    public byte[] instructions;

    @Shadow
    @Final
    private byte[][] dirmap;

    @Shadow
    protected boolean careful;

    @Unique
    private static final byte[] WORLDFLOW_IDENTITY_MAP = new byte[]{0, 1, 2, 3, 4, 5, 6, 7};
    @Unique
    private static final ThreadLocal<byte[]> WORLDFLOW_FACING_MAP =
            ThreadLocal.withInitial(() -> WORLDFLOW_IDENTITY_MAP);
    @Unique
    private static final ThreadLocal<byte[]> WORLDFLOW_UNFACING_MAP =
            ThreadLocal.withInitial(() -> WORLDFLOW_IDENTITY_MAP);
    @Unique
    private static final ThreadLocal<Boolean> WORLDFLOW_SECOND_CHANCE =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * @author WorldFlow
     * @reason Read per-thread unfacingMap instead of shared instance field.
     */
    @Overwrite
    protected int getCode(int pos) {
        return WORLDFLOW_UNFACING_MAP.get()[this.instructions[pos]];
    }

    /**
     * @author WorldFlow
     * @reason Store facingMap/unfacingMap per thread instead of on shared cached JoCode.
     */
    @Overwrite
    public JoCode setFacing(EnumFacing facing) {
        int faceNum = facing.ordinal();
        WORLDFLOW_FACING_MAP.set(this.dirmap[faceNum]);
        faceNum = faceNum == 4 ? 5 : (faceNum == 5 ? 4 : faceNum);
        WORLDFLOW_UNFACING_MAP.set(this.dirmap[faceNum]);
        return (JoCode) (Object) this;
    }

    /**
     * @author WorldFlow
     * @reason Read per-thread facingMap and copy instructions array to avoid tearing concurrent readers.
     */
    @Overwrite
    public JoCode rotate(EnumFacing dir) {
        this.setFacing(dir);
        byte[] map = WORLDFLOW_FACING_MAP.get();
        byte[] src = this.instructions;
        byte[] rotated = new byte[src.length];
        for (int c = 0; c < src.length; ++c) {
            rotated[c] = map[src[c]];
        }
        this.instructions = rotated;
        return (JoCode) (Object) this;
    }

    @Redirect(
            method = "generate",
            at = @At(value = "FIELD",
                    target = "Lcom/ferreusveritas/dynamictrees/worldgen/JoCode;secondChanceRegen:Z",
                    opcode = Opcodes.GETSTATIC),
            remap = false)
    private boolean worldflow$getSecondChance() {
        return Boolean.TRUE.equals(WORLDFLOW_SECOND_CHANCE.get());
    }

    @Redirect(
            method = "generate",
            at = @At(value = "FIELD",
                    target = "Lcom/ferreusveritas/dynamictrees/worldgen/JoCode;secondChanceRegen:Z",
                    opcode = Opcodes.PUTSTATIC),
            remap = false)
    private void worldflow$setSecondChance(boolean val) {
        WORLDFLOW_SECOND_CHANCE.set(val);
    }

    @Inject(method = "generate", at = @At("HEAD"), remap = false)
    private void worldflow$forensicGenStart(World world, Species species, BlockPos rootPosIn,
                                            Biome biome, EnumFacing facing, int radius,
                                            SafeChunkBounds safeBounds, CallbackInfo ci) {
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        f.depth++;
        if (f.depth > 1) {
            f.secondChance = true;
            return;
        }
        f.reset();
        f.startNanos = System.nanoTime();
        f.dim = (world != null && world.provider != null) ? world.provider.getDimension() : 0;
        int[] cc = ThreadLocalWorldView.currentCenterChunk();
        f.centerCx = cc != null ? cc[0] : (rootPosIn != null ? (rootPosIn.getX() >> 4) : 0);
        f.centerCz = cc != null ? cc[1] : (rootPosIn != null ? (rootPosIn.getZ() >> 4) : 0);
        f.speciesRef = species;
        f.facing = facing != null ? facing.getName() : "null";
        f.radius = radius;
        f.careful = this.careful;
        f.secondChance = Boolean.TRUE.equals(WORLDFLOW_SECOND_CHANCE.get());
        f.instructionsRef = this.instructions;
        if (rootPosIn != null) {
            f.hasRoot = true;
            f.rootX = rootPosIn.getX();
            f.rootY = rootPosIn.getY();
            f.rootZ = rootPosIn.getZ();
            f.crossChunk = ((f.rootX >> 4) != f.centerCx) || ((f.rootZ >> 4) != f.centerCz);
            try {
                f.rootStateStartRef = world.getBlockState(rootPosIn);
            } catch (Throwable ignored) {
            }
        }
        DtForensics.DT_GEN_CALLS.incrementAndGet();
        if (f.dim == 4) {
            DtForensics.DT_GEN_AETHER_CALLS.incrementAndGet();
        }
    }

    @Redirect(
            method = "generate",
            at = @At(value = "INVOKE",
                    target = "Lcom/ferreusveritas/dynamictrees/api/TreeHelper;getBranch(Lnet/minecraft/block/state/IBlockState;)Lcom/ferreusveritas/dynamictrees/blocks/BlockBranch;"),
            remap = false)
    private BlockBranch worldflow$traceBranchNull(IBlockState treeState) {
        BlockBranch branch = TreeHelper.getBranch(treeState);
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        if (f.depth >= 1) {
            f.treeStateAtReadRef = treeState;
            if (branch == null) {
                f.treeBranchNull = true;
                f.treeRadiusAtRead = 0;
                DtForensics.DT_BRANCH_NULL.incrementAndGet();
            } else {
                try {
                    f.treeRadiusAtRead = branch.getRadius(treeState);
                } catch (Throwable ignored) {
                }
            }
        }
        return branch;
    }

    @Redirect(
            method = "generate",
            at = @At(value = "INVOKE",
                    target = "Lcom/ferreusveritas/dynamictrees/blocks/BlockBranch;analyse(Lnet/minecraft/block/state/IBlockState;Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/util/EnumFacing;Lcom/ferreusveritas/dynamictrees/api/network/MapSignal;)Lcom/ferreusveritas/dynamictrees/api/network/MapSignal;"),
            require = 0,
            remap = false)
    private MapSignal worldflow$traceAnalyse(BlockBranch branch, IBlockState state, World world,
                                             BlockPos pos, EnumFacing fromDir, MapSignal signal) {
        MapSignal res = branch.analyse(state, world, pos, fromDir, signal);
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        if (f.depth >= 1 && res != null) {
            f.analyseCalled = true;
            f.signalFound = res.found;
            f.signalOverflow = res.overflow;
            f.signalDepth = res.depth;
            if (res.found) DtForensics.DT_SIGNAL_FOUND.incrementAndGet();
            if (res.overflow) DtForensics.DT_SIGNAL_OVERFLOW.incrementAndGet();
        }
        return res;
    }

    @Redirect(
            method = "generate",
            at = @At(value = "INVOKE",
                    target = "Lcom/ferreusveritas/dynamictrees/trees/Species;handleRot(Lnet/minecraft/world/World;Ljava/util/List;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/util/math/BlockPos;ILcom/ferreusveritas/dynamictrees/util/SafeChunkBounds;)Z"),
            require = 0,
            remap = false)
    private boolean worldflow$traceHandleRot(Species species, World world, List<BlockPos> ends,
                                             BlockPos rootPos, BlockPos treePos, int soilLife,
                                             SafeChunkBounds safeBounds) {
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        if (f.depth >= 1) {
            f.handleRotCalled = true;
            f.endsCount = ends != null ? ends.size() : -1;
        }
        boolean killed = species.handleRot(world, ends, rootPos, treePos, soilLife, safeBounds);
        if (f.depth >= 1 && killed) {
            f.handleRotKilled = true;
            DtForensics.DT_HANDLE_ROT_KILLED.incrementAndGet();
        }
        return killed;
    }

    @Redirect(
            method = "generate",
            at = @At(value = "INVOKE",
                    target = "Lcom/ferreusveritas/dynamictrees/trees/Species;postGeneration(Lnet/minecraft/world/World;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/world/biome/Biome;ILjava/util/List;Lcom/ferreusveritas/dynamictrees/util/SafeChunkBounds;Lnet/minecraft/block/state/IBlockState;)V"),
            require = 0,
            remap = false)
    private void worldflow$tracePostGen(Species species, World world, BlockPos rootPos, Biome biome,
                                        int radius, List<BlockPos> endPoints, SafeChunkBounds safeBounds,
                                        IBlockState initialDirtState) {
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        if (f.depth >= 1) {
            f.postGenCalled = true;
        }
        species.postGeneration(world, rootPos, biome, radius, endPoints, safeBounds, initialDirtState);
    }

    @Redirect(
            method = "generate",
            at = @At(value = "INVOKE",
                    target = "Lcom/ferreusveritas/dynamictrees/util/SafeChunkBounds;inBounds(Lnet/minecraft/util/math/BlockPos;Z)Z"),
            require = 0,
            remap = false)
    private boolean worldflow$traceLeafBounds(SafeChunkBounds safeBounds, BlockPos pos, boolean gap) {
        boolean in = safeBounds.inBounds(pos, gap);
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        if (f.depth >= 1 && !gap) {
            if (in) f.leafInBounds++;
            else f.leafOob++;
        }
        return in;
    }

    @Redirect(
            method = "generate",
            at = @At(value = "INVOKE",
                    target = "Lcom/ferreusveritas/dynamictrees/api/treedata/ILeavesProperties;getDynamicLeavesState(I)Lnet/minecraft/block/state/IBlockState;"),
            require = 0,
            remap = false)
    private IBlockState worldflow$traceLeafPlaced(ILeavesProperties props, int hydro) {
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        if (f.depth >= 1) {
            f.leafStatesBuilt++;
        }
        return props.getDynamicLeavesState(hydro);
    }

    @Inject(method = "setBlockForGeneration", at = @At("RETURN"), cancellable = true, remap = false)
    private void worldflow$traceForkBlock(World world, Species species, BlockPos pos,
                                          EnumFacing dir, boolean careful,
                                          CallbackInfoReturnable<Boolean> cir) {
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        if (f.depth <= 0) {
            return;
        }
        f.forkAttempted++;
        if (pos != null && (((pos.getX() >> 4) != f.centerCx) || ((pos.getZ() >> 4) != f.centerCz))) {
            f.crossChunk = true;
        }
        boolean failed = Boolean.TRUE.equals(cir.getReturnValue());
        // If setRadius was silently dropped (e.g. rejected by canonical LWW against a truly
        // non-replaceable block in a neighbor chunk), stop this fork immediately instead of
        // continuing upward to emit a floating headless skeleton.
        if (!failed && pos != null && world != null && TreeHelper.getBranch(world.getBlockState(pos)) == null) {
            failed = true;
            cir.setReturnValue(Boolean.TRUE);
        }
        if (failed) {
            if (!f.forkDisabled) {
                f.forkDisabled = true;
                String blk = "null";
                try {
                    blk = DtForensics.fmtState(world.getBlockState(pos));
                } catch (Throwable ignored) {
                }
                f.forkFirstFail = DtForensics.fmtPos(pos) + " dir=" + dir + " existing=" + blk
                        + " probe=[" + ThreadLocalWorldView.probePosForDt(world, pos) + "]";
            }
        } else {
            f.forkPlaced++;
        }
    }

    @Inject(method = "cleanupFrankentree", at = @At("HEAD"), remap = false)
    private void worldflow$traceFrankentree(World world, BlockPos treePos, IBlockState treeState,
                                            List<BlockPos> endPoints, SafeChunkBounds safeBounds,
                                            CallbackInfo ci) {
        long count = DtForensics.DT_FRANKENTREE.incrementAndGet();
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        f.frankentreeCalled = true;
        String details = "count=" + count
                + " treePos=" + DtForensics.fmtPos(treePos)
                + " treeState=" + DtForensics.fmtState(treeState)
                + " ends=" + (endPoints != null ? endPoints.size() : -1)
                + " dMode=" + DynamicTreesDestroyMode.get()
                + " code=" + f.joCode
                + " probe=[" + ThreadLocalWorldView.probePosForDt(world, treePos) + "]";
        DtForensics.emitAnomalyOrWarn("FRANKENTREE", f, details);
    }

    @Inject(method = "generate", at = @At("RETURN"), remap = false)
    private void worldflow$forensicGenEnd(World world, Species species, BlockPos rootPosIn,
                                          Biome biome, EnumFacing facing, int radius,
                                          SafeChunkBounds safeBounds, CallbackInfo ci) {
        DtForensics.TreeFrame f = DtForensics.currentFrame();
        if (f.depth <= 0) {
            return;
        }
        if (f.depth > 1) {
            f.depth--;
            return;
        }
        try {
            if (f.crossChunk) DtForensics.DT_CROSS_CHUNK_TREES.incrementAndGet();
            if (f.crossChunk && f.touchedPublishedChunk) DtForensics.DT_CROSS_CHUNK_PUB_TREES.incrementAndGet();
            if (f.forkDisabled) DtForensics.DT_FORK_DISABLED_EARLY.incrementAndGet();

            String rootStateEnd = "?";
            String treeStateEnd = "?";
            int treeRadiusEnd = -1;
            boolean rootIsRootyEnd = false;
            boolean treeIsBranchEnd = false;
            if (f.hasRoot && world != null) {
                BlockPos rootPos = new BlockPos(f.rootX, f.rootY, f.rootZ);
                BlockPos treePos = rootPos.up();
                try {
                    IBlockState rs = world.getBlockState(rootPos);
                    IBlockState ts = world.getBlockState(treePos);
                    rootStateEnd = DtForensics.fmtState(rs);
                    treeStateEnd = DtForensics.fmtState(ts);
                    rootIsRootyEnd = TreeHelper.isRooty(rs);
                    BlockBranch tb = TreeHelper.getBranch(ts);
                    if (tb != null) {
                        treeIsBranchEnd = true;
                        treeRadiusEnd = tb.getRadius(ts);
                    }
                } catch (Throwable ignored) {
                }
            }

            boolean noLeaves = !f.treeBranchNull && !f.frankentreeCalled && !f.handleRotKilled
                    && f.forkPlaced > 0 && f.leafStatesBuilt == 0;
            boolean stuckR1 = treeIsBranchEnd && treeRadiusEnd == 1;
            boolean rootRevWithBranch = treeIsBranchEnd && !rootIsRootyEnd;
            boolean anomaly = f.treeBranchNull || f.frankentreeCalled || f.signalFound || f.signalOverflow
                    || f.handleRotKilled || noLeaves || stuckR1 || rootRevWithBranch
                    || (f.forkAttempted > 0 && f.forkPlaced == 0);

            if (noLeaves) DtForensics.DT_NO_LEAVES.incrementAndGet();
            if (stuckR1) DtForensics.DT_RADIUS_STUCK_1.incrementAndGet();
            if (rootRevWithBranch) DtForensics.DT_ROOT_REVERTED_WITH_BRANCH.incrementAndGet();

            if (!anomaly && !DtForensics.shouldSampleHealthy(f.dim)) {
                return;
            }
            if (f.species == null) {
                f.species = f.speciesRef != null ? String.valueOf(f.speciesRef) : "null";
            }
            if (f.joCode == null) {
                try {
                    f.joCode = f.instructionsRef != null ? JoCode.encode(f.instructionsRef) : "?";
                } catch (Throwable ignored) {
                    f.joCode = "?";
                }
            }
            if (f.rootStateStart == null) {
                f.rootStateStart = DtForensics.fmtState(f.rootStateStartRef);
            }
            if (f.treeStateAtRead == null) {
                f.treeStateAtRead = DtForensics.fmtState(f.treeStateAtReadRef);
            }
            long us = (System.nanoTime() - f.startNanos) / 1_000L;
            StringBuilder sb = new StringBuilder(384);
            sb.append("us=").append(us)
              .append(" code=").append(f.joCode)
              .append(" 2nd=").append(f.secondChance)
              .append(" xChunk=").append(f.crossChunk)
              .append(" pubTouched=").append(f.touchedPublishedChunk)
              .append(" dMode=").append(DynamicTreesDestroyMode.get())
              .append(" fork=").append(f.forkPlaced).append('/').append(f.forkAttempted)
              .append(" forkDis=").append(f.forkDisabled)
              .append(" bNull=").append(f.treeBranchNull)
              .append(" tRad=").append(f.treeRadiusAtRead).append("->").append(treeRadiusEnd)
              .append(" sig=(").append(f.analyseCalled).append(',').append(f.signalFound)
              .append(',').append(f.signalOverflow).append(",d=").append(f.signalDepth).append(')')
              .append(" frank=").append(f.frankentreeCalled)
              .append(" leafIn=").append(f.leafInBounds).append(" leafOob=").append(f.leafOob)
              .append(" leafSet=").append(f.leafStatesBuilt)
              .append(" ends=").append(f.endsCount)
              .append(" rot=(").append(f.handleRotCalled).append(',').append(f.handleRotKilled).append(')')
              .append(" post=").append(f.postGenCalled)
              .append(" rootStart=").append(f.rootStateStart)
              .append(" treeRead=").append(f.treeStateAtRead)
              .append(" rootEnd=").append(rootStateEnd)
              .append(" treeEnd=").append(treeStateEnd);
            if (f.forkFirstFail != null) {
                sb.append(" firstFail={").append(f.forkFirstFail).append('}');
            }
            if (anomaly && f.hasRoot && world != null) {
                BlockPos rootPos = new BlockPos(f.rootX, f.rootY, f.rootZ);
                sb.append(" rootProbe=[").append(ThreadLocalWorldView.probePosForDt(world, rootPos)).append(']');
                sb.append(" treeProbe=[").append(ThreadLocalWorldView.probePosForDt(world, rootPos.up())).append(']');
                sb.append(" ctx=[").append(ThreadLocalWorldView.currentContextDebugInfo()).append(']');
                String ev = f.treeBranchNull ? "ANOM_BRANCH_NULL"
                        : rootRevWithBranch ? "ANOM_ROOT_REVERT"
                        : stuckR1 ? "ANOM_RADIUS_1"
                        : noLeaves ? "ANOM_NO_LEAVES"
                        : f.frankentreeCalled ? "ANOM_FRANKENTREE"
                        : f.handleRotKilled ? "ANOM_ROT_KILLED"
                        : "ANOM_OTHER";
                DtForensics.emitAnomalyOrWarn(ev, f, sb.toString());
            } else {
                com.cleanroommc.worldflow.debug.WorldFlowTrace.logDt(
                        "HEALTHY_SAMPLE", f.dim, f.centerCx, f.centerCz,
                        f.rootX, f.rootY, f.rootZ, f.species, f.facing, f.radius, f.careful, sb.toString());
            }
        } finally {
            f.depth = 0;
        }
    }
}
