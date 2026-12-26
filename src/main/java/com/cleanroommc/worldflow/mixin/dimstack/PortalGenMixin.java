package com.cleanroommc.worldflow.mixin.dimstack;

import cd4017be.dimstack.Objects;
import cd4017be.dimstack.block.Portal;
import cd4017be.dimstack.core.PortalConfiguration;
import cd4017be.dimstack.worldgen.PortalGen;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.common.DimensionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Optimizes {@link PortalGen#placePortals} with a precomputed 16-entry portal {@link IBlockState}
 * lookup table (eliminating up to 4x {@code withProperty} calls per column), hoisted
 * {@link ExtendedBlockStorage} section references, and skip-unchanged writes.
 */
@Mixin(value = PortalGen.class, remap = false)
public abstract class PortalGenMixin {

    @Shadow static boolean genImmediate;

    @Shadow
    public static void retrogenBedrock(Chunk chunk) {
        throw new AssertionError();
    }

    @Unique
    private static volatile IBlockState[] worldflow$portalLut;

    @Unique
    private static IBlockState[] worldflow$getPortalLut() {
        IBlockState[] lut = worldflow$portalLut;
        if (lut == null) {
            IBlockState base = Objects.PORTAL.getDefaultState();
            lut = new IBlockState[16];
            for (int i = 0; i < 16; i++) {
                lut[i] = base
                        .withProperty(Portal.solidOther1, (i & 8) != 0)
                        .withProperty(Portal.solidOther2, (i & 4) != 0)
                        .withProperty(Portal.solidThis1, (i & 2) != 0)
                        .withProperty(Portal.solidThis2, (i & 1) != 0);
            }
            worldflow$portalLut = lut;
        }
        return lut;
    }

    @Unique
    private static IBlockState worldflow$readState(Chunk chunk, ExtendedBlockStorage sec,
                                                   boolean useDirect, int x, int y, int z) {
        if (useDirect) {
            return (sec != null && sec != Chunk.NULL_BLOCK_STORAGE)
                    ? sec.get(x & 15, y & 15, z & 15) : Blocks.AIR.getDefaultState();
        }
        return chunk.getBlockState(x, y, z);
    }

    /**
     * @author WorldFlow
     * @reason Precomputed 16-entry IBlockState LUT + hoisted ExtendedBlockStorage reads + skip unchanged writes.
     */
    @Overwrite
    public static void placePortals(Chunk chunk, int y, boolean update, PortalConfiguration neighb, int Y) {
        if (update && PortalConfiguration.retrogen > 1) {
            retrogenBedrock(chunk);
        }
        IBlockState[] lut = worldflow$getPortalLut();
        int y1 = y == 0 ? 1 : y - 1;
        int y2 = y1 + y1 - y;
        int x0 = chunk.x << 4;
        int z0 = chunk.z << 4;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        World world = chunk.getWorld();
        WorldServer world_ = DimensionManager.getWorld(neighb.dimId);

        ThreadLocalWorldView.GenerationWorkerContext ctx = ThreadLocalWorldView.getContext();
        boolean useDirect = ctx == null || !ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunk.x, chunk.z));
        ExtendedBlockStorage[] secs = chunk.getBlockStorageArray();
        ExtendedBlockStorage secY = (y >= 0 && y < 256) ? secs[y >> 4] : null;
        ExtendedBlockStorage secY1 = (y1 >= 0 && y1 < 256) ? secs[y1 >> 4] : null;
        ExtendedBlockStorage secY2 = (y2 >= 0 && y2 < 256) ? secs[y2 >> 4] : null;

        Chunk chunk_;
        if (world_ != null
                && (chunk_ = world_.getChunkProvider().getLoadedChunk(chunk.x, chunk.z)) != null
                && (genImmediate || chunk_.getTopFilledSegment() >= Y - 15)) {
            if (update && PortalConfiguration.retrogen > 1) {
                retrogenBedrock(chunk_);
            }
            int y0 = Y == 0 ? 1 : Y - 1;
            int y_ = y0 + y0 - Y;
            boolean useDirect_ = ctx == null || !ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunk_.x, chunk_.z));
            ExtendedBlockStorage[] secs_ = chunk_.getBlockStorageArray();
            ExtendedBlockStorage secCY = (Y >= 0 && Y < 256) ? secs_[Y >> 4] : null;
            ExtendedBlockStorage secY0 = (y0 >= 0 && y0 < 256) ? secs_[y0 >> 4] : null;
            ExtendedBlockStorage secY_ = (y_ >= 0 && y_ < 256) ? secs_[y_ >> 4] : null;

            for (int dz = 0; dz < 16; dz++) {
                int z = z0 + dz;
                for (int dx = 0; dx < 16; dx++) {
                    int x = x0 + dx;
                    IBlockState olds = worldflow$readState(chunk, secY, useDirect, x, y, z);
                    if (olds.getMaterial() == Objects.M_PORTAL) {
                        continue;
                    }
                    int s2 = Portal.isSolid(worldflow$readState(chunk, secY2, useDirect, x, y2, z)) ? 1 : 0;
                    int s1 = Portal.isSolid(worldflow$readState(chunk, secY1, useDirect, x, y1, z)) ? 1 : 0;
                    int s_ = Portal.isSolid(worldflow$readState(chunk_, secY_, useDirect_, x, y_, z)) ? 1 : 0;
                    int s0 = Portal.isSolid(worldflow$readState(chunk_, secY0, useDirect_, x, y0, z)) ? 1 : 0;

                    IBlockState state = lut[(s0 << 3) | (s_ << 2) | (s1 << 1) | s2];
                    IBlockState state_ = lut[(s1 << 3) | (s2 << 2) | (s0 << 1) | s_];
                    if (olds != state) {
                        pos.setPos(x, y, z);
                        chunk.setBlockState(pos, state);
                        if (update) {
                            world.notifyBlockUpdate(pos, olds, state, 2);
                        }
                    }
                    IBlockState olds_ = worldflow$readState(chunk_, secCY, useDirect_, x, Y, z);
                    if (olds_ != state_) {
                        pos.setPos(x, Y, z);
                        chunk_.setBlockState(pos, state_);
                        world_.notifyBlockUpdate(pos, olds_, state_, 2);
                    }
                }
            }
            return;
        }

        for (int dz = 0; dz < 16; dz++) {
            int z = z0 + dz;
            for (int dx = 0; dx < 16; dx++) {
                int x = x0 + dx;
                IBlockState olds = worldflow$readState(chunk, secY, useDirect, x, y, z);
                if (olds.getMaterial() == Objects.M_PORTAL) {
                    continue;
                }
                int s2 = Portal.isSolid(worldflow$readState(chunk, secY2, useDirect, x, y2, z)) ? 1 : 0;
                int s1 = Portal.isSolid(worldflow$readState(chunk, secY1, useDirect, x, y1, z)) ? 1 : 0;
                int s0 = Portal.isSolid(olds) ? 1 : 0;

                IBlockState state = lut[(s0 << 3) | (s0 << 2) | (s1 << 1) | s2];
                if (olds != state) {
                    pos.setPos(x, y, z);
                    chunk.setBlockState(pos, state);
                    if (update) {
                        world.notifyBlockUpdate(pos, olds, state, 2);
                    }
                }
            }
        }
    }
}
