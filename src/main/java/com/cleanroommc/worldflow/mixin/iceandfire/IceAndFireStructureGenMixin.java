package com.cleanroommc.worldflow.mixin.iceandfire;

import com.github.alexthe666.iceandfire.block.IafBlockRegistry;
import com.github.alexthe666.iceandfire.event.StructureGenerator;
import com.github.alexthe666.iceandfire.structures.WorldGenMyrmexHive;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.block.state.pattern.BlockMatcher;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.feature.WorldGenMinable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Makes Ice and Fire's {@link StructureGenerator} safe and allocation-lean for parallel execution:
 * isolates the stateful {@code JUNGLE_MYRMEX_HIVE} and {@code DESERT_MYRMEX_HIVE}
 * generators per worker thread, stores {@code lastCyclopsCave} in an {@link AtomicReference},
 * caches copper/silver {@link WorldGenMinable} instances (sizes 4..7) and {@code STONE}
 * {@link BlockMatcher}, and scans {@code getNetherHeight} directly via {@link ExtendedBlockStorage}.
 */
@Mixin(value = StructureGenerator.class, remap = false)
public abstract class IceAndFireStructureGenMixin {

    @Unique
    private static final ThreadLocal<WorldGenMyrmexHive> WORLDFLOW_JUNGLE_HIVE =
            ThreadLocal.withInitial(() -> new WorldGenMyrmexHive(true));

    @Unique
    private static final ThreadLocal<WorldGenMyrmexHive> WORLDFLOW_DESERT_HIVE =
            ThreadLocal.withInitial(() -> new WorldGenMyrmexHive(false));

    @Unique
    private static final WorldGenMinable[] WORLDFLOW_COPPER_GENS = new WorldGenMinable[4];

    @Unique
    private static final WorldGenMinable[] WORLDFLOW_SILVER_GENS = new WorldGenMinable[4];

    @Unique
    private static final BlockMatcher WORLDFLOW_STONE_MATCHER = BlockMatcher.forBlock(Blocks.STONE);

    @Unique
    private final AtomicReference<BlockPos> worldflow$lastCyclopsCave = new AtomicReference<>();

    @Redirect(
            method = "generate",
            at = @At(
                    value = "NEW",
                    target = "net/minecraft/world/gen/feature/WorldGenMinable"
            ),
            remap = false,
            require = 0
    )
    private WorldGenMinable worldflow$cachedOreGen(IBlockState state, int blockCount) {
        if (blockCount >= 4 && blockCount <= 7) {
            int idx = blockCount - 4;
            Block block = state.getBlock();
            if (block == IafBlockRegistry.copperOre) {
                WorldGenMinable cached = WORLDFLOW_COPPER_GENS[idx];
                if (cached == null) {
                    cached = new WorldGenMinable(state, blockCount);
                    WORLDFLOW_COPPER_GENS[idx] = cached;
                }
                return cached;
            }
            if (block == IafBlockRegistry.silverOre) {
                WorldGenMinable cached = WORLDFLOW_SILVER_GENS[idx];
                if (cached == null) {
                    cached = new WorldGenMinable(state, blockCount);
                    WORLDFLOW_SILVER_GENS[idx] = cached;
                }
                return cached;
            }
        }
        return new WorldGenMinable(state, blockCount);
    }

    @Redirect(
            method = "generate",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/block/state/pattern/BlockMatcher;forBlock(Lnet/minecraft/block/Block;)Lnet/minecraft/block/state/pattern/BlockMatcher;",
                    remap = true
            ),
            remap = false,
            require = 0
    )
    private BlockMatcher worldflow$cachedStoneMatcher(Block block) {
        return block == Blocks.STONE ? WORLDFLOW_STONE_MATCHER : BlockMatcher.forBlock(block);
    }

    /**
     * @author WorldFlow
     * @reason Eliminate up to 510 BlockPos allocations per Nether structure roll via direct storage scan.
     */
    @Overwrite
    private BlockPos getNetherHeight(World world, BlockPos pos) {
        int x = pos.getX();
        int z = pos.getZ();
        int ccx = x >> 4;
        int ccz = z >> 4;
        Chunk ch = world.getChunkProvider().getLoadedChunk(ccx, ccz);
        boolean useDirect = ch != null && !com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.hasStagedOverlayForChunk(ccx, ccz);
        if (useDirect) {
            ExtendedBlockStorage[] secs = ch.getBlockStorageArray();
            int lx = x & 15;
            int lz = z & 15;
            for (int i = 0; i < 255; i++) {
                ExtendedBlockStorage sec = secs[i >> 4];
                if (sec == null || sec == Chunk.NULL_BLOCK_STORAGE) {
                    continue;
                }
                if (sec.get(lx, i & 15, lz).getBlock() != Blocks.NETHERRACK) {
                    continue;
                }
                int yUp = i + 1;
                ExtendedBlockStorage secUp = secs[yUp >> 4];
                if (secUp == null || secUp == Chunk.NULL_BLOCK_STORAGE
                        || secUp.get(lx, yUp & 15, lz).getBlock() == Blocks.AIR) {
                    return new BlockPos(x, i, z);
                }
            }
            return null;
        }
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos(x, 0, z);
        for (int i = 0; i < 255; i++) {
            mpos.setPos(x, i, z);
            if (world.getBlockState(mpos).getBlock() == Blocks.NETHERRACK) {
                mpos.setPos(x, i + 1, z);
                if (world.isAirBlock(mpos)) {
                    return new BlockPos(x, i, z);
                }
            }
        }
        return null;
    }

    @Redirect(
            method = "*",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/github/alexthe666/iceandfire/event/StructureGenerator;JUNGLE_MYRMEX_HIVE:Lcom/github/alexthe666/iceandfire/structures/WorldGenMyrmexHive;",
                    opcode = Opcodes.GETSTATIC
            ),
            remap = false,
            require = 0
    )
    private static WorldGenMyrmexHive worldflow$threadJungleHive() {
        return WORLDFLOW_JUNGLE_HIVE.get();
    }

    @Redirect(
            method = "*",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/github/alexthe666/iceandfire/event/StructureGenerator;DESERT_MYRMEX_HIVE:Lcom/github/alexthe666/iceandfire/structures/WorldGenMyrmexHive;",
                    opcode = Opcodes.GETSTATIC
            ),
            remap = false,
            require = 0
    )
    private static WorldGenMyrmexHive worldflow$threadDesertHive() {
        return WORLDFLOW_DESERT_HIVE.get();
    }

    @Redirect(
            method = "generate",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/github/alexthe666/iceandfire/event/StructureGenerator;lastCyclopsCave:Lnet/minecraft/util/math/BlockPos;",
                    opcode = Opcodes.GETFIELD
            ),
            remap = false,
            require = 0
    )
    private BlockPos worldflow$getLastCyclops(StructureGenerator self) {
        return this.worldflow$lastCyclopsCave.get();
    }

    @Redirect(
            method = "generate",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/github/alexthe666/iceandfire/event/StructureGenerator;lastCyclopsCave:Lnet/minecraft/util/math/BlockPos;",
                    opcode = Opcodes.PUTFIELD
            ),
            remap = false,
            require = 0
    )
    private void worldflow$setLastCyclops(StructureGenerator self, BlockPos pos) {
        this.worldflow$lastCyclopsCave.set(pos);
    }
}
