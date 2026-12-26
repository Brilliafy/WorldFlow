package com.cleanroommc.worldflow.mixin.quark;

import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.Rotation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.gen.IChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import vazkii.quark.world.feature.NetherFossils;
import vazkii.quark.world.world.NetherFossilGenerator;

import java.util.Random;

/**
 * Replaces per-step {@code pos.down()} allocations in Quark's {@link NetherFossilGenerator}
 * with a single {@link BlockPos.MutableBlockPos} and caches {@code Rotation.values()}.
 */
@Mixin(value = NetherFossilGenerator.class, remap = false)
public abstract class QuarkNetherFossilGeneratorMixin {

    @Unique
    private static final Rotation[] WORLDFLOW_ROTATIONS = Rotation.values();

    @Redirect(
            method = "generateFossil",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Rotation;values()[Lnet/minecraft/util/Rotation;"),
            remap = false,
            require = 0
    )
    private Rotation[] worldflow$cachedRotations() {
        return WORLDFLOW_ROTATIONS;
    }

    @Shadow
    private void generateFossil(World world, Random random, BlockPos pos) {
        throw new AssertionError();
    }

    /**
     * @author WorldFlow
     * @reason Use MutableBlockPos for vertical lava search instead of allocating per y step.
     */
    @Overwrite
    public void generate(Random random, int chunkX, int chunkZ, World world, IChunkGenerator chunkGenerator, IChunkProvider chunkProvider) {
        if (world.provider.isNether() && random.nextInt(NetherFossils.chance) == 0) {
            int x = chunkX * 16 + random.nextInt(16) + 8;
            int z = chunkZ * 16 + random.nextInt(16) + 8;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, 40, z);
            IBlockState stateAt;
            do {
                stateAt = world.getBlockState(pos);
                pos.setPos(x, pos.getY() - 1, z);
            } while (stateAt.getBlock().isAir(stateAt, world, pos) && pos.getY() > 0);
            if (stateAt.getBlock() == Blocks.LAVA) {
                this.generateFossil(world, random, new BlockPos(x, pos.getY() + random.nextInt(2), z));
            }
        }
    }
}
