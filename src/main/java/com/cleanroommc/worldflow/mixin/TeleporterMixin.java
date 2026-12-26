package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.pipeline.ChunkStatus;
import com.cleanroommc.worldflow.pipeline.GenerationPriority;
import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.entity.Entity;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.Teleporter;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates the 26-30 s server-thread freeze when returning through a Nether/dimension portal
 * into ungenerated terrain. Vanilla {@code Teleporter.placeInExistingPortal} brute-forces
 * {@code ±128} blocks (289 chunks, 16.9M {@code getBlockState} calls), forcing synchronous
 * terrain/OTG generation on the single server tick thread while all WorldFlow workers sit idle.
 *
 * <p>Instead, scan only already-loaded or on-disk chunks (section-by-section, skipping empty sky
 * sections) and immediately submit async {@code PLAYER}-priority requests for the ungenerated
 * landing ring so every worker streams it in parallel.</p>
 */
@Mixin(Teleporter.class)
public abstract class TeleporterMixin {

    @Shadow
    @Final
    protected WorldServer world;

    @Shadow
    @Final
    protected Long2ObjectMap<Teleporter.PortalPosition> destinationCoordinateCache;

    @Inject(method = "placeInExistingPortal", at = @At("HEAD"), cancellable = true)
    private void worldflow$fastPortalSearch(Entity entityIn, float rotationYaw,
                                            CallbackInfoReturnable<Boolean> cir) {
        if (this.world == null || this.world.isRemote) {
            return;
        }
        int ex = MathHelper.floor(entityIn.posX);
        int ez = MathHelper.floor(entityIn.posZ);
        long cacheKey = ChunkPos.asLong(ex, ez);
        if (this.destinationCoordinateCache.containsKey(cacheKey)) {
            // Fast cache hit: let vanilla run its exact BlockPattern / rotation / motion math.
            return;
        }

        int entityCx = ex >> 4;
        int entityCz = ez >> 4;
        int entityY = MathHelper.floor(entityIn.posY);
        int minX = ex - 128;
        int maxX = ex + 128;
        int minZ = ez - 128;
        int maxZ = ez + 128;
        int maxY = this.world.getActualHeight() - 1;

        double bestDistSq = -1.0D;
        BlockPos bestPos = null;
        BlockPos origin = new BlockPos(entityIn);
        net.minecraft.world.gen.ChunkProviderServer cps = this.world.getChunkProvider();
        GenerationScheduler scheduler = GenerationScheduler.getInstance();

        for (int cx = minX >> 4; cx <= (maxX >> 4); cx++) {
            for (int cz = minZ >> 4; cz <= (maxZ >> 4); cz++) {
                Chunk chunk = cps.getLoadedChunk(cx, cz);
                if (chunk == null) {
                    boolean onDisk = cps.chunkLoader != null && cps.chunkLoader.isChunkGeneratedAt(cx, cz);
                    if (onDisk) {
                        // Only load already-saved chunks within ±3 chunks synchronously to find existing base portals.
                        if (Math.abs(cx - entityCx) <= 3 && Math.abs(cz - entityCz) <= 3) {
                            chunk = cps.loadChunk(cx, cz);
                        }
                    } else if (Math.abs(cx - entityCx) <= 4 && Math.abs(cz - entityCz) <= 4) {
                        // Ungenerated landing ring: stream across all WorldFlow workers in parallel!
                        scheduler.requestChunk(this.world, cx, cz, ChunkStatus.FULL, GenerationPriority.PLAYER);
                    }
                    if (chunk == null) {
                        continue;
                    }
                }

                ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
                int baseX = cx << 4;
                int baseZ = cz << 4;
                for (int sy = Math.min(sections.length - 1, maxY >> 4); sy >= 0; sy--) {
                    ExtendedBlockStorage sec = sections[sy];
                    if (sec == null || sec == Chunk.NULL_BLOCK_STORAGE || sec.isEmpty()) {
                        continue;
                    }
                    int baseY = sy << 4;
                    for (int lx = 0; lx < 16; lx++) {
                        int wx = baseX + lx;
                        if (wx < minX || wx > maxX) continue;
                        for (int lz = 0; lz < 16; lz++) {
                            int wz = baseZ + lz;
                            if (wz < minZ || wz > maxZ) continue;
                            for (int ly = 15; ly >= 0; ly--) {
                                if (sec.get(lx, ly, lz).getBlock() == Blocks.PORTAL) {
                                    int wy = baseY + ly;
                                    while (wy > 0) {
                                        ExtendedBlockStorage below = sections[(wy - 1) >> 4];
                                        if (below == null || below == Chunk.NULL_BLOCK_STORAGE
                                                || below.get(lx, (wy - 1) & 15, lz).getBlock() != Blocks.PORTAL) {
                                            break;
                                        }
                                        wy--;
                                    }
                                    double dx = wx - origin.getX();
                                    double dy = wy - origin.getY();
                                    double dz = wz - origin.getZ();
                                    double dSq = dx * dx + dy * dy + dz * dz;
                                    if (bestDistSq < 0.0D || dSq < bestDistSq) {
                                        bestDistSq = dSq;
                                        bestPos = new BlockPos(wx, wy, wz);
                                    }
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }

        if (bestPos != null) {
            this.destinationCoordinateCache.put(cacheKey,
                    ((Teleporter) (Object) this).new PortalPosition(bestPos, this.world.getTotalWorldTime()));
            // Fall through into vanilla's containsKey(cacheKey) fast-path for exact placement & velocity.
            return;
        }
        cir.setReturnValue(false);
    }
}
