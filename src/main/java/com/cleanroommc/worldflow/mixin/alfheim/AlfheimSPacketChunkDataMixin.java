package com.cleanroommc.worldflow.mixin.alfheim;

import com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.world.chunk.Chunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Prevents Alfheim-1.7's {@code SPacketChunkDataMixin} from synchronously flushing the
 * entire world's light update queue on the main server thread when building a packet for
 * a chunk whose lighting is already populated (fixes L4).
 *
 * <p>Works together with {@link AlfheimLightingEngineMixin#worldflow$skipPacketLightFlush},
 * avoiding any fragile reference to Alfheim's synthetic Mixin handler name.</p>
 */
@Mixin(value = SPacketChunkData.class, priority = 1100)
public abstract class AlfheimSPacketChunkDataMixin {

    @Inject(method = "<init>(Lnet/minecraft/world/chunk/Chunk;I)V", at = @At("HEAD"))
    private static void worldflow$beforeChunkPacketInit(Chunk chunk, int changedSectionFilter, CallbackInfo ci) {
        if (chunk != null && chunk.isLightPopulated()) {
            AlfheimThreadLocalLight.setSkipPacketLightFlush(true);
        }
    }

    @Inject(method = "<init>(Lnet/minecraft/world/chunk/Chunk;I)V", at = @At("RETURN"))
    private void worldflow$afterChunkPacketInit(Chunk chunk, int changedSectionFilter, CallbackInfo ci) {
        AlfheimThreadLocalLight.setSkipPacketLightFlush(false);
    }
}
