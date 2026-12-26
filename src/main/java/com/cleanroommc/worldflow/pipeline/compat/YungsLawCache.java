package com.cleanroommc.worldflow.pipeline.compat;

import com.yungnickyoung.minecraft.yungslaw.YungsLaw;
import com.yungnickyoung.minecraft.yungslaw.config.io.ConfigLoader;
import com.yungnickyoung.minecraft.yungslaw.config.util.ConfigHolder;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-dimension cached config & thread-local flat scratch buffer for Yung's Law
 * {@code BlockGenerator} (eliminates parsing 3 block-name arrays and allocating
 * {@code HashSet}s + 3D {@code int[][][]} on every single chunk).
 */
public final class YungsLawCache {

    public static final class CachedConfig {
        public final boolean enableOreDeletion;
        public final int radius;
        public final int maxAltitude;
        public final boolean enableLiquidSafety;
        public final IBlockState hardBlock;
        public final Set<IBlockState> oreWhitelist;
        public final Set<IBlockState> safeBlocks;
        public final Set<IBlockState> untouchableBlocks;
        public final byte airClass;

        public CachedConfig(ConfigHolder cfg) {
            this.enableOreDeletion = cfg.enableOreDeletion.get();
            this.radius = cfg.genDistance.get();
            this.maxAltitude = cfg.maxAltitude.get();
            this.enableLiquidSafety = cfg.enableLiquidSafety.get();
            this.hardBlock = resolveHardBlock(cfg.hardBlock.get());
            this.oreWhitelist = resolveBlockSet(cfg.oreWhitelist.get());
            this.safeBlocks = resolveBlockSet(cfg.safeBlocks.get());
            this.untouchableBlocks = resolveBlockSet(cfg.untouchableBlocks.get());
            IBlockState air = Blocks.AIR.getDefaultState();
            this.airClass = classifyState(air, this.safeBlocks, this.untouchableBlocks, this.oreWhitelist,
                    this.enableOreDeletion, this.enableLiquidSafety);
        }
    }

    private static final ConcurrentHashMap<Integer, CachedConfig> CACHE = new ConcurrentHashMap<>();
    private static final ThreadLocal<byte[]> SCRATCH = new ThreadLocal<>();
    private static final ThreadLocal<byte[]> DILATION_Y_SCRATCH = new ThreadLocal<>();
    private static final ThreadLocal<byte[]> DILATION_Z_SCRATCH = new ThreadLocal<>();
    private static final ThreadLocal<int[]> DILATION_CNT_SCRATCH = new ThreadLocal<>();
    private static final IBlockState AIR_STATE = Blocks.AIR.getDefaultState();

    public static CachedConfig getConfig(int dim) {
        CachedConfig cached = CACHE.get(dim);
        if (cached != null) {
            return cached;
        }
        ConfigHolder holder;
        synchronized (YungsLaw.configMap) {
            holder = YungsLaw.configMap.computeIfAbsent(dim, ConfigLoader::loadConfigFromFileForDimension);
        }
        CachedConfig created = new CachedConfig(holder);
        CACHE.putIfAbsent(dim, created);
        return CACHE.get(dim);
    }

    public static byte[] getScratch(int size) {
        byte[] buf = SCRATCH.get();
        if (buf == null || buf.length < size) {
            buf = new byte[size];
            SCRATCH.set(buf);
        }
        return buf;
    }

    public static byte[] getDilationYScratch(int size) {
        byte[] buf = DILATION_Y_SCRATCH.get();
        if (buf == null || buf.length < size) {
            buf = new byte[size];
            DILATION_Y_SCRATCH.set(buf);
        }
        return buf;
    }

    public static byte[] getDilationZScratch(int size) {
        byte[] buf = DILATION_Z_SCRATCH.get();
        if (buf == null || buf.length < size) {
            buf = new byte[size];
            DILATION_Z_SCRATCH.set(buf);
        }
        return buf;
    }

    public static int[] getDilationCountScratch(int size) {
        int[] buf = DILATION_CNT_SCRATCH.get();
        if (buf == null || buf.length < size) {
            buf = new int[size];
            DILATION_CNT_SCRATCH.set(buf);
        }
        return buf;
    }

    public static void clear() {
        CACHE.clear();
    }

    public static byte classifyState(IBlockState state, Set<IBlockState> safe, Set<IBlockState> untouchable,
                                     Set<IBlockState> ores, boolean enableOreDeletion, boolean enableLiquidSafety) {
        if (safe.contains(state) || (enableLiquidSafety && state.getMaterial().isLiquid())) {
            return 0;
        }
        if (untouchable.contains(state)) {
            return -1;
        }
        if (enableOreDeletion && ores.contains(state)) {
            return 3;
        }
        return 2;
    }

    public static byte classifyStateFast(IBlockState state, CachedConfig cfg) {
        if (state == AIR_STATE) {
            return cfg.airClass;
        }
        return classifyState(state, cfg.safeBlocks, cfg.untouchableBlocks,
                cfg.oreWhitelist, cfg.enableOreDeletion, cfg.enableLiquidSafety);
    }

    private static Set<IBlockState> resolveBlockSet(String[] blockNames) {
        Set<IBlockState> out = new ReferenceOpenHashSet<>();
        if (blockNames == null) {
            return out;
        }
        for (String name : blockNames) {
            try {
                if (name.indexOf('@') > -1) {
                    String[] split = name.split("@", 2);
                    Block b = Block.getBlockFromName(split[0]);
                    if (b != null) {
                        out.add(b.getStateFromMeta(Integer.parseInt(split[1])));
                    }
                } else {
                    Block b = Block.getBlockFromName(name);
                    if (b != null) {
                        out.add(b.getDefaultState());
                    }
                }
            } catch (Exception e) {
                YungsLaw.LOGGER.error("ERROR: Unable to find block {}: {}", name, e);
            }
        }
        return out;
    }

    private static IBlockState resolveHardBlock(String name) {
        try {
            Block b = Block.getBlockFromName(name);
            if (b != null) {
                return b.getDefaultState();
            }
        } catch (Exception e) {
            YungsLaw.LOGGER.error("ERROR: Unable to use block {}: {}", name, e);
        }
        return Blocks.OBSIDIAN.getDefaultState();
    }

    private YungsLawCache() {
    }
}
