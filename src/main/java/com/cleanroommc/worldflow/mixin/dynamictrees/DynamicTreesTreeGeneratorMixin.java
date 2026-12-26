package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.cleanroommc.worldflow.debug.DtForensics;
import com.cleanroommc.worldflow.debug.WorldFlowTrace;
import com.ferreusveritas.dynamictrees.api.worldgen.IGroundFinder;
import com.ferreusveritas.dynamictrees.systems.poissondisc.PoissonDisc;
import com.ferreusveritas.dynamictrees.util.RandomXOR;
import com.ferreusveritas.dynamictrees.util.SafeChunkBounds;
import com.ferreusveritas.dynamictrees.worldgen.BiomeDataBase;
import com.ferreusveritas.dynamictrees.worldgen.TreeGenerator;
import net.minecraft.world.World;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Isolates {@link TreeGenerator}'s shared mutable {@code random} ({@link RandomXOR})
 * per worker thread (proven race: 730/749 Aether trees overlapped across up to 4 threads)
 * and logs {@code FAILGENERATION} counts and sample coordinates.
 */
@Mixin(value = TreeGenerator.class, remap = false)
public abstract class DynamicTreesTreeGeneratorMixin {

    @Unique
    private static final ThreadLocal<RandomXOR> WORLDFLOW_TREEGEN_RANDOM =
            ThreadLocal.withInitial(RandomXOR::new);

    @Redirect(
            method = "makeTree",
            at = @At(value = "FIELD",
                    target = "Lcom/ferreusveritas/dynamictrees/worldgen/TreeGenerator;random:Lcom/ferreusveritas/dynamictrees/util/RandomXOR;",
                    opcode = Opcodes.GETFIELD),
            remap = false)
    private RandomXOR worldflow$getThreadLocalRandom(TreeGenerator self) {
        return WORLDFLOW_TREEGEN_RANDOM.get();
    }

    @Inject(method = "makeTree", at = @At("HEAD"), remap = false)
    private void worldflow$traceMakeTreeStart(World world, BiomeDataBase dbase, PoissonDisc circle,
                                              IGroundFinder groundFinder, SafeChunkBounds safeBounds,
                                              CallbackInfoReturnable<TreeGenerator.EnumGeneratorResult> cir) {
        int active = DtForensics.DT_MAKETREE_ACTIVE.incrementAndGet();
        if (active > 1) {
            DtForensics.DT_MAKETREE_CONCURRENT_HITS.incrementAndGet();
            DtForensics.DT_MAKETREE_MAX_CONCURRENCY.accumulateAndGet(active, Math::max);
        }
    }

    @Inject(method = "makeTree", at = @At("RETURN"), remap = false)
    private void worldflow$traceMakeTreeEnd(World world, BiomeDataBase dbase, PoissonDisc circle,
                                            IGroundFinder groundFinder, SafeChunkBounds safeBounds,
                                            CallbackInfoReturnable<TreeGenerator.EnumGeneratorResult> cir) {
        DtForensics.DT_MAKETREE_ACTIVE.decrementAndGet();
        TreeGenerator.EnumGeneratorResult res = cir.getReturnValue();
        int dim = (world != null && world.provider != null) ? world.provider.getDimension() : 0;
        if (res == TreeGenerator.EnumGeneratorResult.GENERATED) {
            DtForensics.DT_MAKETREE_GEN_OK.incrementAndGet();
            if (dim == 4) {
                DtForensics.DT_MAKETREE_GEN_OK_AETHER.incrementAndGet();
            }
        } else if (res == TreeGenerator.EnumGeneratorResult.FAILGENERATION) {
            long n = DtForensics.DT_MAKETREE_FAIL_GEN.incrementAndGet();
            if (dim == 4) {
                DtForensics.DT_MAKETREE_FAIL_GEN_AETHER.incrementAndGet();
            }
            if (n <= 100L || (dim == 4 && n <= 300L)) {
                int cx = circle != null ? (circle.x >> 4) : 0;
                int cz = circle != null ? (circle.z >> 4) : 0;
                int rx = circle != null ? circle.x : 0;
                int rz = circle != null ? circle.z : 0;
                int rad = circle != null ? circle.radius : -1;
                WorldFlowTrace.logDt("MAKETREE_FAIL", dim, cx, cz, rx, 0, rz, "?", "?", rad, false,
                        "result=" + res);
            }
        }
    }
}
