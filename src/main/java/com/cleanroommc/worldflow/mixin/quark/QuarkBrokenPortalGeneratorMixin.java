package com.cleanroommc.worldflow.mixin.quark;

import net.minecraft.util.Rotation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.gen.IChunkGenerator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import vazkii.quark.base.handler.DimensionConfig;
import vazkii.quark.world.feature.BrokenNetherPortals;
import vazkii.quark.world.world.BrokenPortalGenerator;

import java.util.Random;

/**
 * Replaces per-step {@code pos.down()} allocations in Quark's {@link BrokenPortalGenerator}
 * and caches {@code Rotation.values()}.
 */
@Mixin(value = BrokenPortalGenerator.class, remap = false)
public abstract class QuarkBrokenPortalGeneratorMixin {

    @Shadow @Final private DimensionConfig dims;

    @Unique
    private static final Rotation[] WORLDFLOW_ROTATIONS = Rotation.values();

    @Redirect(
            method = "makeBrokenPortal",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Rotation;values()[Lnet/minecraft/util/Rotation;"),
            remap = false,
            require = 0
    )
    private static Rotation[] worldflow$cachedRotations() {
        return WORLDFLOW_ROTATIONS;
    }

    /**
     * @author WorldFlow
     * @reason Use MutableBlockPos for vertical ground search instead of allocating per y step.
     */
    @Overwrite
    public void generate(Random random, int chunkX, int chunkZ, World world, IChunkGenerator chunkGenerator, IChunkProvider chunkProvider) {
        if (!this.dims.canSpawnHere(world) || random.nextDouble() > BrokenNetherPortals.chance) {
            return;
        }
        int x = chunkX * 16 + 8 + random.nextInt(16);
        int z = chunkZ * 16 + 8 + random.nextInt(16);
        int y = random.nextInt(100) + 20;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
        while (world.isAirBlock(pos)) {
            int ny = pos.getY() - 1;
            if (ny < 10) {
                return;
            }
            pos.setPos(x, ny, z);
            if (!world.isBlockFullCube(pos)) {
                continue;
            }
            BrokenPortalGenerator.makeBrokenPortal(world, new BlockPos(x, ny + 1, z));
            break;
        }
    }
}
