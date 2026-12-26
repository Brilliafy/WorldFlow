package com.cleanroommc.worldflow.mixin.betternether;

import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import paulevs.betternether.structures.big.BigStructure;
import paulevs.betternether.structures.big.StructureChunk;
import paulevs.betternether.structures.big.StructurePos;

import java.util.HashMap;

/**
 * Fixes BetterNether's {@code BigStructure.getStructureChunk} memory/NBT leak (read-only
 * {@code getBlockState} previously allocated and permanently inserted empty {@code StructureChunk}s
 * into {@code data} and serialized them into {@code bn_city.nbt}), eliminates {@code containsKey}
 * double lookups, and skips empty 16-block Y bands in {@code setChunk}.
 */
@Mixin(value = BigStructure.class, remap = false)
public abstract class BigStructureMixin {

    @Shadow protected HashMap<StructurePos, StructureChunk> data;
    @Shadow protected int chunksGenerated;
    @Shadow protected BlockPos pos;
    @Shadow protected int maxHeight;
    @Shadow protected int minHeight;
    @Shadow protected int chunkMinX;
    @Shadow protected int chunkMaxX;
    @Shadow protected int chunkMinZ;
    @Shadow protected int chunkMaxZ;

    /**
     * @author WorldFlow
     * @reason Single map lookup instead of containsKey + get.
     */
    @Overwrite
    protected StructureChunk getStructureChunk(int x, int y, int z) {
        StructurePos key = new StructurePos(x >> 4, y >> 4, z >> 4);
        StructureChunk chunk = this.data.get(key);
        if (chunk == null) {
            chunk = new StructureChunk();
            this.data.put(key, chunk);
        }
        return chunk;
    }

    /**
     * @author WorldFlow
     * @reason Read-only lookup: do not allocate or permanently leak empty StructureChunks.
     */
    @Overwrite
    public IBlockState getBlockState(int x, int y, int z) {
        StructureChunk chunk = this.data.get(new StructurePos(x >> 4, y >> 4, z >> 4));
        return chunk != null ? chunk.getBlockState(x & 15, y & 15, z & 15) : null;
    }

    /**
     * @author WorldFlow
     * @reason Cache 2x2 StructureChunks per 16-block Y slice, skip empty bands in O(1), and avoid leaking empty chunks.
     */
    @Overwrite
    public boolean setChunk(World world, int cx, int cz) {
        if (cx < this.chunkMinX || cx > this.chunkMaxX || cz < this.chunkMinZ || cz > this.chunkMaxZ) {
            return false;
        }
        int sx = (cx << 4) | 8;
        int sz = (cz << 4) | 8;
        int ox = this.pos.getX();
        int oy = this.pos.getY();
        int oz = this.pos.getZ();
        int px0 = sx - ox;
        int pz0 = sz - oz;
        int scx0 = px0 >> 4;
        int scx1 = (px0 + 15) >> 4;
        int scz0 = pz0 >> 4;
        int scz1 = (pz0 + 15) >> 4;
        boolean spanX = scx1 != scx0;
        boolean spanZ = scz1 != scz0;

        int minH = this.minHeight;
        int maxH = this.maxHeight;
        HashMap<StructurePos, StructureChunk> map = this.data;

        int lastScy = Integer.MIN_VALUE;
        StructureChunk sc00 = null, sc10 = null, sc01 = null, sc11 = null;

        for (int y = minH; y <= maxH; y++) {
            int py = y - oy;
            int scy = py >> 4;
            if (scy != lastScy) {
                lastScy = scy;
                sc00 = map.get(new StructurePos(scx0, scy, scz0));
                sc10 = spanX ? map.get(new StructurePos(scx1, scy, scz0)) : null;
                sc01 = spanZ ? map.get(new StructurePos(scx0, scy, scz1)) : null;
                sc11 = (spanX && spanZ) ? map.get(new StructurePos(scx1, scy, scz1)) : null;
                if (sc00 == null && sc10 == null && sc01 == null && sc11 == null) {
                    y += 15 - (py & 15);
                    continue;
                }
            }
            int ly = py & 15;
            for (int x = 0; x < 16; x++) {
                int wx = sx + x;
                int px = wx - ox;
                boolean xHi = (px >> 4) != scx0;
                int lx = px & 15;
                StructureChunk cx0 = xHi ? sc10 : sc00;
                StructureChunk cx1 = xHi ? sc11 : sc01;
                if (cx0 == null && cx1 == null) {
                    continue;
                }
                for (int z = 0; z < 16; z++) {
                    int wz = sz + z;
                    int pz = wz - oz;
                    StructureChunk sc = ((pz >> 4) != scz0) ? cx1 : cx0;
                    if (sc == null) {
                        continue;
                    }
                    IBlockState state = sc.getBlockState(lx, ly, pz & 15);
                    if (state != null) {
                        world.setBlockState(new BlockPos(wx, y, wz), state);
                    }
                }
            }
        }
        this.chunksGenerated++;
        return true;
    }
}
