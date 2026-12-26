package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.ferreusveritas.dynamictrees.worldgen.BiomeRadiusCoordinator;
import com.ferreusveritas.dynamictrees.worldgen.TreeGenerator;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.NoiseGeneratorPerlin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.function.Function;

/**
 * Eliminates per-sample {@code new BlockPos(x + 8, 0, z + 8)} allocations inside
 * {@code BiomeRadiusCoordinator.getRadiusAtCoords} and {@code runPass} using a
 * thread-local {@link BlockPos.MutableBlockPos}.
 */
@Mixin(value = BiomeRadiusCoordinator.class, remap = false)
public abstract class DynamicTreesBiomeRadiusMixin {

    @Shadow public NoiseGeneratorPerlin noiseGenerator;
    @Shadow @Final protected TreeGenerator treeGenerator;
    @Shadow @Final protected World world;
    @Shadow protected int pass;
    @Shadow protected Function<Integer, Integer> chunkMultipass;

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> WORLDFLOW_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    /**
     * @author WorldFlow
     * @reason Reuse thread-local MutableBlockPos for biome lookups during Poisson disc solving.
     */
    @Overwrite
    public int getRadiusAtCoords(int x, int z) {
        int rad = this.chunkMultipass.apply(this.pass);
        if (rad >= 2 && rad <= 8) {
            return rad;
        }
        BlockPos.MutableBlockPos pos = WORLDFLOW_POS.get();
        pos.setPos(x + 8, 0, z + 8);
        Biome biome = this.world.getBiome(pos);
        double noiseDensity = (this.noiseGenerator.getValue((double) x / 128.0, (double) z / 128.0) + 1.0) * 0.5;
        double density = this.treeGenerator.getBiomeDataBase(this.world).getDensity(biome)
                .getDensity(this.world.rand, noiseDensity);
        double size = (1.0 - density) * 9.0;
        int kindaRandom = (x * 674365771 ^ z * 254326997) >> 4;
        int shakelow = (kindaRandom & 3) % 3;
        int shakehigh = (kindaRandom & 12) % 3;
        return MathHelper.clamp((int) size, 2 + shakelow, 8 - shakehigh);
    }

    /**
     * @author WorldFlow
     * @reason Reuse thread-local MutableBlockPos for multipass biome lookup.
     */
    @Overwrite
    public boolean runPass(int chunkX, int chunkZ, int pass) {
        this.pass = pass;
        if (pass == 0) {
            BlockPos.MutableBlockPos pos = WORLDFLOW_POS.get();
            pos.setPos((chunkX << 4) + 8, 0, (chunkZ << 4) + 8);
            Biome biome = this.world.getBiome(pos);
            this.chunkMultipass = this.treeGenerator.getBiomeDataBase(this.world).getMultipass(biome);
        }
        return this.chunkMultipass.apply(pass) >= 0;
    }
}
