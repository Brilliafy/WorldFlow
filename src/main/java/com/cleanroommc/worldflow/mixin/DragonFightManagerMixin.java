package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.pipeline.ChunkStatus;
import com.cleanroommc.worldflow.pipeline.GenerationPriority;
import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import net.minecraft.block.state.pattern.BlockPattern;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityEndPortal;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.end.DragonFightManager;
import net.minecraft.world.gen.feature.WorldGenEndPodium;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import javax.annotation.Nullable;

/**
 * Prevents {@code DragonFightManager} ({@code loadChunks}, {@code hasDragonBeenKilled},
 * and {@code findExitPortal}) from forcing synchronous vanilla {@code provideChunk}
 * overrides on 289 End chunks (-8..8). Submits missing chunks asynchronously through
 * {@link GenerationScheduler} and skips null entries until they publish.
 */
@Mixin(DragonFightManager.class)
public abstract class DragonFightManagerMixin {

    @Shadow
    @Final
    private WorldServer world;

    @Shadow
    @Final
    private BlockPattern portalPattern;

    @Shadow
    @Nullable
    private BlockPos exitPortalLocation;

    @Redirect(
            method = "loadChunks",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/WorldServer;getChunk(II)Lnet/minecraft/world/chunk/Chunk;"
            )
    )
    private Chunk worldflow$asyncLoadEndChunk(WorldServer world, int x, int z) {
        Chunk loaded = world.getChunkProvider().getLoadedChunk(x, z);
        if (loaded != null) {
            return loaded;
        }
        GenerationScheduler.getInstance().requestChunk(world, x, z, ChunkStatus.FULL, GenerationPriority.PLAYER);
        return null;
    }

    @Inject(method = "hasDragonBeenKilled", at = @At("HEAD"), cancellable = true)
    private void worldflow$asyncHasDragonBeenKilled(CallbackInfoReturnable<Boolean> cir) {
        for (int i = -8; i <= 8; ++i) {
            for (int j = -8; j <= 8; ++j) {
                Chunk chunk = this.world.getChunkProvider().getLoadedChunk(i, j);
                if (chunk == null) {
                    GenerationScheduler.getInstance().requestChunk(this.world, i, j, ChunkStatus.FULL, GenerationPriority.PLAYER);
                    continue;
                }
                for (TileEntity tileentity : chunk.getTileEntityMap().values()) {
                    if (tileentity instanceof TileEntityEndPortal) {
                        cir.setReturnValue(true);
                        return;
                    }
                }
            }
        }
        cir.setReturnValue(false);
    }

    @Inject(method = "findExitPortal", at = @At("HEAD"), cancellable = true)
    private void worldflow$asyncFindExitPortal(CallbackInfoReturnable<BlockPattern.PatternHelper> cir) {
        for (int i = -8; i <= 8; ++i) {
            for (int j = -8; j <= 8; ++j) {
                Chunk chunk = this.world.getChunkProvider().getLoadedChunk(i, j);
                if (chunk == null) {
                    GenerationScheduler.getInstance().requestChunk(this.world, i, j, ChunkStatus.FULL, GenerationPriority.PLAYER);
                    continue;
                }
                for (TileEntity tileentity : chunk.getTileEntityMap().values()) {
                    if (tileentity instanceof TileEntityEndPortal) {
                        BlockPattern.PatternHelper helper = this.portalPattern.match(this.world, tileentity.getPos());
                        if (helper != null) {
                            BlockPos blockpos = helper.translateOffset(3, 3, 3).getPos();
                            if (this.exitPortalLocation == null && blockpos.getX() == 0 && blockpos.getZ() == 0) {
                                this.exitPortalLocation = blockpos;
                            }
                            cir.setReturnValue(helper);
                            return;
                        }
                    }
                }
            }
        }
        int podiumChunkX = WorldGenEndPodium.END_PODIUM_LOCATION.getX() >> 4;
        int podiumChunkZ = WorldGenEndPodium.END_PODIUM_LOCATION.getZ() >> 4;
        if (this.world.getChunkProvider().getLoadedChunk(podiumChunkX, podiumChunkZ) == null) {
            cir.setReturnValue(null);
            return;
        }
        int k = this.world.getHeight(WorldGenEndPodium.END_PODIUM_LOCATION).getY();
        for (int l = k; l >= 0; --l) {
            BlockPattern.PatternHelper helper = this.portalPattern.match(this.world,
                    new BlockPos(WorldGenEndPodium.END_PODIUM_LOCATION.getX(), l, WorldGenEndPodium.END_PODIUM_LOCATION.getZ()));
            if (helper != null) {
                if (this.exitPortalLocation == null) {
                    this.exitPortalLocation = helper.translateOffset(3, 3, 3).getPos();
                }
                cir.setReturnValue(helper);
                return;
            }
        }
        cir.setReturnValue(null);
    }
}
