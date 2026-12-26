package com.cleanroommc.worldflow.mixin.aether;

import com.cleanroommc.worldflow.pipeline.compat.AetherMetrics;
import com.gildedgames.the_aether.world.ChunkProviderAether;
import com.gildedgames.the_aether.world.gen.MapGenGoldenDungeon;
import com.gildedgames.the_aether.world.gen.MapGenLargeColdAercloud;
import com.gildedgames.the_aether.world.gen.MapGenQuicksoil;
import com.gildedgames.the_aether.world.gen.MapGenSilverDungeon;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkPrimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Random;

/**
 * Lightweight instrumentation around {@code ChunkProviderAether.generateChunk} to separate
 * terrain noise ({@code setBlocksInChunk}), surface building, and mapgen structure costs
 * (dim=4 BASE averaged 218.02ms/chunk vs OTG's 36.38ms).
 */
@Mixin(value = ChunkProviderAether.class, remap = false)
public abstract class ChunkProviderAetherMixin {

    @Shadow private Random rand;
    @Shadow private World worldObj;
    @Shadow private MapGenQuicksoil quicksoilGen;
    @Shadow private MapGenLargeColdAercloud largeColdAercloudStructure;
    @Shadow private MapGenSilverDungeon silverDungeonStructure;
    @Shadow private MapGenGoldenDungeon goldenDungeonStructure;

    @Shadow public abstract void setBlocksInChunk(int x, int z, ChunkPrimer chunkPrimer);
    @Shadow public abstract void buildSurfaces(int i, int j, ChunkPrimer chunkPrimer, Biome[] biomesIn);

    /**
     * @author WorldFlow
     * @reason Record per-phase Aether BASE timings without changing generation semantics.
     */
    @Overwrite
    public Chunk func_185932_a(int x, int z) {
        this.rand.setSeed((long) x * 341873128712L + (long) z * 132897987541L);
        ChunkPrimer chunkPrimer = new ChunkPrimer();
        Biome[] biomesForGeneration = this.worldObj.getBiomeProvider().getBiomes(new Biome[0], x * 16, z * 16, 16, 16);
        long t0 = System.nanoTime();
        this.setBlocksInChunk(x, z, chunkPrimer);
        long t1 = System.nanoTime();
        this.buildSurfaces(x, z, chunkPrimer, biomesForGeneration);
        long t2 = System.nanoTime();
        this.quicksoilGen.generate(this.worldObj, x, z, chunkPrimer);
        this.largeColdAercloudStructure.generate(this.worldObj, x, z, chunkPrimer);
        this.silverDungeonStructure.generate(this.worldObj, x, z, chunkPrimer);
        this.goldenDungeonStructure.generate(this.worldObj, x, z, chunkPrimer);
        long t3 = System.nanoTime();
        AetherMetrics.CALLS.incrementAndGet();
        AetherMetrics.BLOCKS_NANOS.addAndGet(t1 - t0);
        AetherMetrics.SURFACE_NANOS.addAndGet(t2 - t1);
        AetherMetrics.MAPGEN_NANOS.addAndGet(t3 - t2);
        Chunk chunk = new Chunk(this.worldObj, chunkPrimer, x, z);
        byte[] chunkBiomes = chunk.getBiomeArray();
        for (int i = 0; i < chunkBiomes.length; ++i) {
            chunkBiomes[i] = (byte) Biome.getIdForBiome(biomesForGeneration[i]);
        }
        chunk.generateSkylightMap();
        return chunk;
    }
}
