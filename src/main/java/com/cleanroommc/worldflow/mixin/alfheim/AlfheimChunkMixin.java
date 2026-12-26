package com.cleanroommc.worldflow.mixin.alfheim;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight;
import dev.redstudio.alfheim.api.IChunkLightingData;
import dev.redstudio.alfheim.lighting.LightUtil;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Patches Alfheim-1.7's {@code ChunkMixin} behavior at {@code priority = 1100} without
 * forking Alfheim's jar:
 * <ul>
 *   <li><b>L2</b>: Off-thread {@code checkLight()} resolves the 3x3 neighborhood through
 *       {@link AlfheimThreadLocalLight#getChunkFast} so {@code lightPopulated=true} is set
 *       on the worker instead of pushing 100% of chunks to main-thread {@code processPendingLights}.</li>
 *   <li><b>L3</b>: Redirects neighbor lookups inside {@code alfheim$relightSkylightColumn} and
 *       {@code alfheim$scheduleRelightChecksForBoundary} to the worker stencil.</li>
 *   <li><b>L5</b>: Skips Alfheim's 16 synchronous main-thread boundary relight scans inside
 *       {@code onLoad()} when {@link AlfheimThreadLocalLight#isSkipOnLoadRelight()} is active
 *       for chunks already lit on workers.</li>
 *   <li><b>L7</b>: Fixes {@code alfheim$getCachedLightFor} returning {@code 15} for
 *       {@code EnumSkyBlock.BLOCK} in empty sky-exposed sections ({@code NULL_BLOCK_STORAGE}).</li>
 * </ul>
 */
@Mixin(value = Chunk.class, priority = 1100)
public abstract class AlfheimChunkMixin {

    @Shadow
    @Final
    private World world;

    @Shadow
    @Final
    public int x;

    @Shadow
    @Final
    public int z;

    @Shadow
    @Final
    private ExtendedBlockStorage[] storageArrays;

    @Shadow
    public abstract boolean canSeeSky(BlockPos pos);

    @Shadow
    public abstract void setTerrainPopulated(boolean terrainPopulated);

    @Shadow
    public abstract void setLightPopulated(boolean lightPopulated);

    @Unique
    private static void worldflow$initChunkLighting(Chunk chunk, World world) {
        int xBase = chunk.x << 4;
        int zBase = chunk.z << 4;
        BlockPos.PooledMutableBlockPos mutablePos = BlockPos.PooledMutableBlockPos.retain(xBase, 0, zBase);
        try {
            if (world.isAreaLoaded(mutablePos.add(-16, 0, -16), mutablePos.add(31, 255, 31), false)) {
                ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
                for (int i = 0; i < sections.length; i++) {
                    ExtendedBlockStorage storage = sections[i];
                    if (storage == Chunk.NULL_BLOCK_STORAGE) {
                        continue;
                    }
                    int yBase = i << 4;
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                mutablePos.setPos(xBase + x, yBase + y, zBase + z);
                                if (LightUtil.getLightValueForPos(storage.getData().get(x, y, z), world, mutablePos, chunk) > 0) {
                                    world.checkLightFor(EnumSkyBlock.BLOCK, mutablePos);
                                }
                            }
                        }
                    }
                }
                if (world.provider.hasSkyLight()) {
                    ((IChunkLightingData) chunk).alfheim$setSkylightUpdatedPublic();
                }
                ((IChunkLightingData) chunk).alfheim$setLightInitialized(true);
            }
        } finally {
            mutablePos.release();
        }
    }

    /** Fixes L2: stencil-aware worker checkLight() that marks lightPopulated=true once initialized. */
    @Inject(method = "checkLight()V", at = @At("HEAD"), cancellable = true)
    private void worldflow$onCheckLightGenerating(CallbackInfo ci) {
        if (!ThreadLocalWorldView.isGenerating()) {
            return;
        }
        Chunk self = (Chunk) (Object) this;
        this.setTerrainPopulated(true);
        if (!((IChunkLightingData) self).alfheim$isLightInitialized()) {
            worldflow$initChunkLighting(self, this.world);
        }
        if (((IChunkLightingData) self).alfheim$isLightInitialized()) {
            this.setLightPopulated(true);
        }
        ci.cancel();
    }

    /** Fixes L3: skylight column relight sees unpublished stencil neighbors. */
    @Redirect(method = "alfheim$relightSkylightColumn",
              at = @At(value = "INVOKE",
                       target = "Lnet/minecraft/world/chunk/IChunkProvider;func_186026_b(II)Lnet/minecraft/world/chunk/Chunk;"),
              remap = false, require = 0)
    private Chunk worldflow$relightGetChunk(IChunkProvider provider, int cx, int cz) {
        return AlfheimThreadLocalLight.getChunkFast(this.world, cx, cz);
    }

    /** Fixes L3: boundary relight sees unpublished stencil neighbors. */
    @Redirect(method = "alfheim$scheduleRelightChecksForBoundary",
              at = @At(value = "INVOKE",
                       target = "Lnet/minecraft/world/chunk/IChunkProvider;func_186026_b(II)Lnet/minecraft/world/chunk/Chunk;"),
              remap = false, require = 0)
    private Chunk worldflow$boundaryGetChunk(IChunkProvider provider, int cx, int cz) {
        return AlfheimThreadLocalLight.getChunkFast(this.world, cx, cz);
    }

    /** Fixes L5: skip synchronous main-thread boundary relight scans for worker-lit chunks on load. */
    @Inject(method = "alfheim$scheduleRelightChecksForBoundary",
            at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void worldflow$skipOnLoadBoundaryRelight(Chunk chunk, Chunk nChunk, Chunk sChunk,
                                                     EnumSkyBlock lightType, int xOffset, int zOffset,
                                                     net.minecraft.util.EnumFacing.AxisDirection axisDirection,
                                                     CallbackInfo ci) {
        if (AlfheimThreadLocalLight.isSkipOnLoadRelight()) {
            AlfheimThreadLocalLight.LIGHT_ONLOAD_SKIP_COUNT.incrementAndGet();
            ci.cancel();
        }
    }

    /** Fixes L7: return 0 for EnumSkyBlock.BLOCK on empty sky-exposed sections (NULL_BLOCK_STORAGE). */
    @Inject(method = "alfheim$getCachedLightFor",
            at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void worldflow$fixNullStorageCachedLight(EnumSkyBlock lightType, BlockPos blockPos,
                                                     CallbackInfoReturnable<Byte> cir) {
        int y = blockPos.getY();
        if (y < 0 || y >= 256) {
            cir.setReturnValue((byte) 0);
            return;
        }
        ExtendedBlockStorage storage = this.storageArrays[y >> 4];
        if (storage == Chunk.NULL_BLOCK_STORAGE) {
            cir.setReturnValue(lightType == EnumSkyBlock.SKY && this.canSeeSky(blockPos)
                    ? (byte) lightType.defaultLightValue : (byte) 0);
        }
    }
}
