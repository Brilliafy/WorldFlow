package com.cleanroommc.worldflow.mixin.alfheim;

import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import com.cleanroommc.worldflow.pipeline.ProtoChunk;
import com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import dev.redstudio.alfheim.utils.WorldChunkSlice;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Populates Alfheim's 5x5 {@link WorldChunkSlice} from the worker's pre-acquired stencil
 * and dimension-safe in-flight/cached ProtoChunks when generating off-thread so
 * {@code recheckGapsForColumn} sees finalized terrain across the full 5x5 ring.
 */
@Mixin(value = WorldChunkSlice.class, remap = false)
public abstract class AlfheimWorldChunkSliceMixin {

    @Shadow
    @Final
    private Chunk[] chunks;

    @Inject(method = "<init>", at = @At("RETURN"), remap = false)
    private void worldflow$fillFromStencil(IChunkProvider chunkProvider, int x, int z, CallbackInfo ci) {
        if (!ThreadLocalWorldView.isGenerating()) {
            return;
        }
        World world = ThreadLocalWorldView.getCurrentWorld();
        if (world == null) {
            return;
        }
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                int idx = (dx + 2) * 5 + (dz + 2);
                if (this.chunks[idx] != null) {
                    continue;
                }
                int cx = x + dx;
                int cz = z + dz;
                ProtoChunk local = ThreadLocalWorldView.getLocalProtoChunk(world, cx, cz);
                if (local == null) {
                    local = GenerationScheduler.getInstance().getProtoChunkAny(world, ChunkPos.asLong(cx, cz));
                }
                if (local != null && local.getChunk() != null) {
                    this.chunks[idx] = local.getChunk();
                } else {
                    this.chunks[idx] = PublishedChunkMirror.get(world, cx, cz);
                }
            }
        }
    }
}
