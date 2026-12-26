package com.cleanroommc.worldflow.mixin.dimstack;

import cd4017be.dimstack.worldgen.TransitionGen;
import net.minecraft.block.state.IBlockState;
import net.minecraft.world.chunk.ChunkPrimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * VerticallyStackedDimensions' TransitionGen stores ChunkPrimer in a shared instance field,
 * causing NullPointerException when parallel BaseGen workers generate Nether chunks together.
 * Redirect reads/writes of {@code this.cp} to a ThreadLocal (lock-free).
 */
@Mixin(value = TransitionGen.class, remap = false)
public abstract class TransitionGenMixin {

    @Unique
    private static final ThreadLocal<ChunkPrimer> worldflow$activePrimer = new ThreadLocal<>();

    @Redirect(
            method = "generate",
            at = @At(value = "FIELD",
                    target = "Lcd4017be/dimstack/worldgen/TransitionGen;cp:Lnet/minecraft/world/chunk/ChunkPrimer;",
                    opcode = 181 /* Opcodes.PUTFIELD */),
            remap = false)
    private void worldflow$setPrimer(TransitionGen self, ChunkPrimer cp) {
        if (cp == null) {
            worldflow$activePrimer.remove();
        } else {
            worldflow$activePrimer.set(cp);
        }
    }

    @Redirect(
            method = "place",
            at = @At(value = "FIELD",
                    target = "Lcd4017be/dimstack/worldgen/TransitionGen;cp:Lnet/minecraft/world/chunk/ChunkPrimer;",
                    opcode = 180 /* Opcodes.GETFIELD */),
            remap = false)
    private ChunkPrimer worldflow$getPrimer(TransitionGen self) {
        return worldflow$activePrimer.get();
    }

    @Redirect(
            method = "place",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/chunk/ChunkPrimer;func_177855_a(IIILnet/minecraft/block/state/IBlockState;)V"),
            remap = false)
    private void worldflow$safeSetBlockState(ChunkPrimer cp, int x, int y, int z, IBlockState state) {
        if (cp != null) {
            cp.setBlockState(x, y, z, state);
        }
    }
}
