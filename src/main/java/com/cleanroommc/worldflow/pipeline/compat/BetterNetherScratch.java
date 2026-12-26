package com.cleanroommc.worldflow.pipeline.compat;

import net.minecraft.util.math.BlockPos;
import paulevs.betternether.biomes.NetherBiome;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;

/**
 * Per-worker scratch state and stamp-invalidated biome ID cache for BetterNether parallel
 * chunk generation. Standalone top-level class to avoid synthetic Mixin constructor params.
 */
public final class BetterNetherScratch {
    public static final int CACHE_BITS = 14; // 16,384 slots
    public static final int CACHE_SIZE = 1 << CACHE_BITS;

    public final NetherBiome[][][] bio = new NetherBiome[8][64][8];
    public final BlockPos.MutableBlockPos popPos = new BlockPos.MutableBlockPos();
    public final BlockPos.MutableBlockPos tmpPos = new BlockPos.MutableBlockPos();
    public final Random coordRand = new Random();
    public final ArrayList<BlockPos> removeList = new ArrayList<BlockPos>(128);
    public final int[] idKeys = new int[CACHE_SIZE];
    public final int[] idVals = new int[CACHE_SIZE];
    public final int[] idStamps = new int[CACHE_SIZE];
    public int idStamp = 0;

    public BetterNetherScratch() {
    }

    public int nextStamp() {
        int s = this.idStamp + 1;
        if (s == 0) {
            Arrays.fill(this.idStamps, 0);
            s = 1;
        }
        this.idStamp = s;
        return s;
    }
}
