package com.cleanroommc.worldflow.mixin;

import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.gen.feature.WorldGenBigTree;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Random;

/**
 * {@link WorldGenBigTree} stores mutable per-call state ({@code world}, {@code basePos},
 * {@code foliageCoords}, {@code rand}) on the instance and clears {@code this.world = null}
 * on exit. Biomes such as Traverse's {@code BiomeMiniJungle} share one singleton instance
 * across workers in Lost Cities, causing {@code NullPointerException: worldIn is null}
 * inside {@code limb()}.
 */
@Mixin(WorldGenBigTree.class)
public abstract class WorldGenBigTreeMixin {

    @Shadow private Random rand;
    @Shadow private World world;
    @Shadow private BlockPos basePos;
    @Shadow int heightLimit;
    @Shadow int heightLimitLimit;

    @Shadow private boolean validTreeLocation() { throw new AssertionError(); }
    @Shadow void generateLeafNodeList() { throw new AssertionError(); }
    @Shadow void generateLeaves() { throw new AssertionError(); }
    @Shadow void generateTrunk() { throw new AssertionError(); }
    @Shadow void generateLeafNodeBases() { throw new AssertionError(); }

    /**
     * @author WorldFlow
     * @reason Guard shared mutable WorldGenBigTree instance fields with per-instance lock and try/finally cleanup.
     */
    @Overwrite
    public boolean generate(World worldIn, Random rand, BlockPos position) {
        synchronized (this) {
            this.world = worldIn;
            this.basePos = position;
            this.rand = new Random(rand.nextLong());
            try {
                if (this.heightLimit == 0) {
                    this.heightLimit = 5 + this.rand.nextInt(this.heightLimitLimit);
                }
                if (!this.validTreeLocation()) {
                    return false;
                }
                this.generateLeafNodeList();
                this.generateLeaves();
                this.generateTrunk();
                this.generateLeafNodeBases();
                return true;
            } finally {
                this.world = null;
            }
        }
    }
}
