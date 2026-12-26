package com.cleanroommc.worldflow.pipeline.isolation;

import com.cleanroommc.worldflow.WorldFlow;
import net.minecraft.init.Biomes;
import net.minecraft.world.World;
import net.minecraft.world.WorldProviderEnd;
import net.minecraft.world.WorldProviderHell;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.biome.BiomeProviderSingle;
import net.minecraft.world.gen.ChunkGeneratorOverworld;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraft.world.gen.MapGenBase;
import net.minecraft.world.gen.MapGenCaves;
import net.minecraft.world.gen.MapGenRavine;
import net.minecraft.world.gen.structure.MapGenMineshaft;
import net.minecraft.world.gen.structure.MapGenScatteredFeature;
import net.minecraft.world.gen.structure.MapGenStronghold;
import net.minecraft.world.gen.structure.MapGenVillage;
import net.minecraft.world.gen.structure.StructureOceanMonument;
import net.minecraft.world.gen.structure.WoodlandMansion;

import com.pg85.otg.forge.world.ForgeWorld;
import net.minecraft.world.gen.NoiseGeneratorOctaves;
import net.minecraft.world.gen.NoiseGeneratorPerlin;
import net.minecraft.world.gen.NoiseGeneratorSimplex;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.terraingen.InitNoiseGensEvent;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.WeakHashMap;

/**
 * Thread-local generator and biome context.
 * Provides completely isolated chunk generators and biome providers per worker thread,
 * eliminating array sharing, RNG collisions, and noise buffer corruption.
 */
public class WorkerGeneratorContext {

    private static final java.util.concurrent.atomic.AtomicLong WORLD_EPOCH =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final ThreadLocal<WorkerGeneratorContext> THREAD_LOCAL = ThreadLocal.withInitial(WorkerGeneratorContext::new);
    private long localEpoch = -1L;

    public final MapGenBase caves = new MapGenCaves();
    public final MapGenBase ravines = new MapGenRavine();
    public final MapGenMineshaft mineshaft = new MapGenMineshaft();
    public final MapGenVillage village = new MapGenVillage();
    public final MapGenStronghold stronghold = new MapGenStronghold();
    public final MapGenScatteredFeature scatteredFeature = new MapGenScatteredFeature();
    public final StructureOceanMonument oceanMonument = new StructureOceanMonument();
    public final Random rand = new Random();

    private WoodlandMansion woodlandMansion;
    private final Map<Integer, IChunkGenerator> chunkGenerators = new HashMap<>();
    private final Map<Integer, World> generatorWorlds = new HashMap<>();
    private final Map<World, BiomeProvider> biomeProviders = new WeakHashMap<>();

    public static void clearCurrentThread() {
        THREAD_LOCAL.remove();
    }
    private final Map<MapGenBase, MapGenBase> workerCavesGens = new WeakHashMap<>();

    public WoodlandMansion getWoodlandMansion(ChunkGeneratorOverworld provider) {
        if (this.woodlandMansion == null && provider != null) {
            this.woodlandMansion = new WoodlandMansion(provider);
        }
        return this.woodlandMansion;
    }

    public IChunkGenerator getChunkGenerator(WorldServer world) {
        if (world == null) {
            return null;
        }
        int dim = world.provider != null ? world.provider.getDimension() : 0;
        IChunkGenerator gen = this.generatorWorlds.get(dim) == world ? this.chunkGenerators.get(dim) : null;
        if (gen != null) {
            return gen;
        }

        try {
            IChunkGenerator mainGen = world.getChunkProvider() != null ? world.getChunkProvider().chunkGenerator : null;
            if (mainGen != null && "com.pg85.otg.forge.generator.OTGChunkGenerator".equals(mainGen.getClass().getName())) {
                try {
                    ForgeWorld forgeWorld = null;
                    if (com.pg85.otg.OTG.getEngine() instanceof com.pg85.otg.forge.ForgeEngine) {
                        forgeWorld = ((com.pg85.otg.forge.ForgeEngine) com.pg85.otg.OTG.getEngine()).getWorld(world);
                    }
                    if (forgeWorld == null) {
                        Field fWorld = mainGen.getClass().getDeclaredField("world");
                        fWorld.setAccessible(true);
                        forgeWorld = (ForgeWorld) fWorld.get(mainGen);
                    }
                    if (forgeWorld != null) {
                        gen = new com.pg85.otg.forge.generator.OTGChunkGenerator(forgeWorld);
                    }
                } catch (Throwable t) {
                    WorldFlow.LOGGER.warn("[WorldFlow] Failed to create dedicated OTGChunkGenerator for worker, falling back to main generator", t);
                    gen = mainGen;
                }
            } else if (mainGen != null && shouldIsolateGenerator(mainGen)) {
                try {
                    IChunkGenerator workerGen = world.provider != null ? world.provider.createChunkGenerator() : null;
                    if (workerGen != null && workerGen != mainGen && workerGen.getClass() == mainGen.getClass()) {
                        shareStructureMaps(mainGen, workerGen);
                        gen = workerGen;
                        WorldFlow.LOGGER.info("[WorldFlow] Created thread-isolated {} for dim {} on {}",
                                workerGen.getClass().getSimpleName(), dim, Thread.currentThread().getName());
                    } else {
                        gen = mainGen;
                    }
                } catch (Throwable t) {
                    WorldFlow.LOGGER.warn("[WorldFlow] Failed to create dedicated {} for worker, falling back to main generator",
                            mainGen.getClass().getSimpleName(), t);
                    gen = mainGen;
                }
            } else if (mainGen != null) {
                gen = mainGen;
            } else if (world.provider != null) {
                gen = world.provider.createChunkGenerator();
            }
        } catch (Throwable t) {
            WorldFlow.LOGGER.warn("[WorldFlow] Failed to initialize chunk generator for dimension {}, falling back to provider generator", dim, t);
        }

        if (gen == null && world.getChunkProvider() != null) {
            gen = world.getChunkProvider().chunkGenerator;
        }

        if (gen != null) {
            this.chunkGenerators.put(dim, gen);
            this.generatorWorlds.put(dim, world);
            if ("com.pg85.otg.forge.generator.OTGChunkGenerator".equals(gen.getClass().getName())) {
                fireInitNoiseGensEvent(world, gen);
            }
        }
        return gen;
    }

    /**
     * Vanilla, BOP, Lost Cities, Aether, NuclearCraft Wasteland, and DimStack Void chunk
     * generators keep mutable per-chunk scratch buffers (noise arrays, heightmaps, primer
     * drivers, rand, biome arrays, structure generators) on the instance. Give each worker
     * its own isolated instance so dimensions never shred or corrupt chunks concurrently.
     */
    private static boolean shouldIsolateGenerator(IChunkGenerator gen) {
        String cn = gen.getClass().getName();
        return cn.startsWith("net.minecraft.world.gen.ChunkGenerator")
                || cn.startsWith("biomesoplenty.common.world.ChunkGenerator")
                || cn.equals("mcjty.lostcities.dimensions.world.LostCityChunkGenerator")
                || cn.equals("com.gildedgames.the_aether.world.ChunkProviderAether")
                || cn.equals("nc.worldgen.dimension.ChunkGeneratorWasteland")
                || cn.equals("cd4017be.dimstack.core.ChunkGeneratorVoid")
                || cn.equals("srpmixins.world.SRPChunkGenerator");
    }

    /**
     * Shares {@code MapGenStructure.structureMap} (already backed by ConcurrentLong2ObjectMap)
     * between {@code mainGen} and each worker generator so structure lookups (/locate,
     * isInsideStructure, EndCity/Fortress queries) stay unified while noise arrays stay isolated.
     */
    private static void shareStructureMaps(IChunkGenerator mainGen, IChunkGenerator workerGen) {
        Field structureMapField = null;
        for (Class<?> c = net.minecraft.world.gen.structure.MapGenStructure.class;
             c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (it.unimi.dsi.fastutil.longs.Long2ObjectMap.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    structureMapField = f;
                    break;
                }
            }
            if (structureMapField != null) break;
        }
        if (structureMapField == null) {
            return;
        }
        for (Class<?> c = mainGen.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!net.minecraft.world.gen.structure.MapGenStructure.class.isAssignableFrom(f.getType())) {
                    continue;
                }
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object mainStruct = f.get(mainGen);
                    Object workerStruct = f.get(workerGen);
                    if (mainStruct instanceof net.minecraft.world.gen.structure.MapGenStructure
                            && workerStruct instanceof net.minecraft.world.gen.structure.MapGenStructure
                            && mainStruct.getClass() == workerStruct.getClass()) {
                        Object sharedMap = structureMapField.get(mainStruct);
                        if (sharedMap != null) {
                            structureMapField.set(workerStruct, sharedMap);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public ForgeWorld getForgeWorld(World world, IChunkGenerator generator) {
        if (world == null) {
            return null;
        }
        try {
            if (com.pg85.otg.OTG.getEngine() instanceof com.pg85.otg.forge.ForgeEngine) {
                ForgeWorld fw = ((com.pg85.otg.forge.ForgeEngine) com.pg85.otg.OTG.getEngine()).getWorld(world);
                if (fw != null) {
                    return fw;
                }
            }
        } catch (Throwable ignored) {
        }
        if (generator != null && "com.pg85.otg.forge.generator.OTGChunkGenerator".equals(generator.getClass().getName())) {
            try {
                Field fWorld = generator.getClass().getDeclaredField("world");
                fWorld.setAccessible(true);
                return (ForgeWorld) fWorld.get(generator);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    public static void fireInitNoiseGensEvent(World world, IChunkGenerator gen) {
        try {
            if (world == null) {
                return;
            }
            Random r = new Random(world.getSeed());
            NoiseGeneratorOctaves lperlin1 = new NoiseGeneratorOctaves(r, 16);
            NoiseGeneratorOctaves lperlin2 = new NoiseGeneratorOctaves(r, 16);
            NoiseGeneratorOctaves perlin = new NoiseGeneratorOctaves(r, 8);
            NoiseGeneratorOctaves scale = new NoiseGeneratorOctaves(r, 10);
            NoiseGeneratorOctaves depth = new NoiseGeneratorOctaves(r, 16);

            InitNoiseGensEvent.Context ctx;
            if (world.provider instanceof WorldProviderHell) {
                NoiseGeneratorOctaves perlin2 = new NoiseGeneratorOctaves(r, 10);
                NoiseGeneratorOctaves perlin3 = new NoiseGeneratorOctaves(r, 16);
                ctx = new InitNoiseGensEvent.ContextHell(lperlin1, lperlin2, perlin, perlin2, perlin3, scale, depth);
            } else if (world.provider instanceof WorldProviderEnd) {
                NoiseGeneratorSimplex island = new NoiseGeneratorSimplex(r);
                ctx = new InitNoiseGensEvent.ContextEnd(lperlin1, lperlin2, perlin, scale, depth, island);
            } else {
                NoiseGeneratorPerlin height = new NoiseGeneratorPerlin(r, 4);
                NoiseGeneratorOctaves forest = new NoiseGeneratorOctaves(r, 8);
                ctx = new InitNoiseGensEvent.ContextOverworld(lperlin1, lperlin2, perlin, height, scale, depth, forest);
            }

            InitNoiseGensEvent<?> event = new InitNoiseGensEvent<>(world, r, ctx);
            MinecraftForge.TERRAIN_GEN_BUS.post(event);
        } catch (Throwable t) {
            WorldFlow.LOGGER.debug("[WorldFlow] Handled exception firing InitNoiseGensEvent", t);
        }
    }

    public MapGenBase getWorkerCavesGen(ForgeWorld forgeWorld, MapGenBase mainCaves) {
        if (mainCaves == null || forgeWorld == null) {
            return null;
        }

        MapGenBase cached = this.workerCavesGens.get(mainCaves);
        if (cached != null) {
            return cached;
        }

        if ("com.yungnickyoung.minecraft.bettercaves.world.MapGenBetterCaves".equals(mainCaves.getClass().getName())) {
            try {
                MapGenBase clone = createWorkerBetterCaves(forgeWorld.getWorld(), mainCaves);
                if (clone != null) {
                    this.workerCavesGens.put(mainCaves, clone);
                    return clone;
                }
            } catch (Throwable t) {
                WorldFlow.LOGGER.warn("[WorldFlow] Failed to create isolated MapGenBetterCaves worker instance", t);
            }
        }

        return null;
    }

    private MapGenBase createWorkerBetterCaves(World world, MapGenBase mainCaves) throws Exception {
        Class<?> bcClass = mainCaves.getClass();

        // 1. Allocate instance without running constructor
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) theUnsafe.get(null);
        MapGenBase workerGen = (MapGenBase) unsafe.allocateInstance(bcClass);

        // 2. Resolve world if null
        if (world == null) {
            for (Class<?> c = bcClass; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (World.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Object val = f.get(mainCaves);
                        if (val instanceof World) {
                            world = (World) val;
                            break;
                        }
                    }
                }
                if (world != null) break;
            }
        }
        if (world == null) {
            return null;
        }

        // 3. Set MapGenBase superclass fields (world, rand, range)
        for (Class<?> c = bcClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                field.setAccessible(true);
                if (World.class.isAssignableFrom(field.getType())) {
                    field.set(workerGen, world);
                } else if (Random.class.isAssignableFrom(field.getType())) {
                    field.set(workerGen, new Random());
                } else if (field.getType() == int.class && ("range".equals(field.getName()) || "field_75040_a".equals(field.getName()))) {
                    field.setInt(workerGen, 8);
                }
            }
        }

        // 4. Resolve config
        Field configField = bcClass.getDeclaredField("config");
        configField.setAccessible(true);
        Object config = configField.get(mainCaves);
        if (config == null && world.provider != null) {
            try {
                Method loadConfig = Class.forName("com.yungnickyoung.minecraft.bettercaves.config.io.ConfigLoader")
                        .getMethod("loadConfigFromFileForDimension", int.class);
                config = loadConfig.invoke(null, world.provider.getDimension());
            } catch (Throwable ignored) {
            }
        }
        if (config == null) {
            config = Class.forName("com.yungnickyoung.minecraft.bettercaves.config.util.ConfigHolder").newInstance();
        }
        configField.set(workerGen, config);

        // 5. Copy defaultCaveGen
        Field defaultCaveGenField = bcClass.getDeclaredField("defaultCaveGen");
        defaultCaveGenField.setAccessible(true);
        Object defaultGen = defaultCaveGenField.get(mainCaves);
        if (defaultGen == null) {
            defaultGen = new MapGenCaves();
        }
        defaultCaveGenField.set(workerGen, defaultGen);

        // 6. Instantiate fresh, isolated controllers
        Class<?> configHolderClass = Class.forName("com.yungnickyoung.minecraft.bettercaves.config.util.ConfigHolder");

        Constructor<?> waterCons = Class.forName("com.yungnickyoung.minecraft.bettercaves.world.WaterRegionController")
                .getConstructor(World.class, configHolderClass);
        Object waterController = waterCons.newInstance(world, config);
        Field waterField = bcClass.getDeclaredField("waterRegionController");
        waterField.setAccessible(true);
        waterField.set(workerGen, waterController);

        Constructor<?> caveCons = Class.forName("com.yungnickyoung.minecraft.bettercaves.world.CaveCarverController")
                .getConstructor(World.class, configHolderClass);
        Object caveController = caveCons.newInstance(world, config);
        Field caveField = bcClass.getDeclaredField("caveCarverController");
        caveField.setAccessible(true);
        caveField.set(workerGen, caveController);

        Constructor<?> cavernCons = Class.forName("com.yungnickyoung.minecraft.bettercaves.world.CavernCarverController")
                .getConstructor(World.class, configHolderClass);
        Object cavernController = cavernCons.newInstance(world, config);
        Field cavernField = bcClass.getDeclaredField("cavernCarverController");
        cavernField.setAccessible(true);
        cavernField.set(workerGen, cavernController);

        WorldFlow.LOGGER.info("[WorldFlow] Created thread-isolated MapGenBetterCaves instance for worker thread: {}", Thread.currentThread().getName());
        return workerGen;
    }

    public BiomeProvider getBiomeProvider(World world) {
        return this.biomeProviders.computeIfAbsent(world, w -> {
            try {
                if (w.provider != null && w.provider.getBiomeProvider() != null) {
                    return w.provider.getBiomeProvider();
                }
            } catch (Throwable ignored) {
            }
            if (w.provider instanceof WorldProviderHell) {
                return new BiomeProviderSingle(Biomes.HELL);
            } else if (w.provider instanceof WorldProviderEnd) {
                return new BiomeProviderSingle(Biomes.SKY);
            } else if (w.getWorldInfo() != null && w.getWorldInfo().getTerrainType() != null) {
                try {
                    return w.getWorldInfo().getTerrainType().getBiomeProvider(w);
                } catch (Throwable t) {
                    return new BiomeProvider(w.getWorldInfo());
                }
            }
            return new BiomeProvider(w.getWorldInfo());
        });
    }

    public void clear() {
        this.chunkGenerators.clear();
        this.generatorWorlds.clear();
        this.biomeProviders.clear();
        this.workerCavesGens.clear();
        this.woodlandMansion = null;
    }

    public static void clearAll() {
        WORLD_EPOCH.incrementAndGet();
        THREAD_LOCAL.remove();
    }

    public static WorkerGeneratorContext get() {
        WorkerGeneratorContext ctx = THREAD_LOCAL.get();
        long cur = WORLD_EPOCH.get();
        if (ctx.localEpoch != cur) {
            ctx.clear();
            ctx.localEpoch = cur;
        }
        return ctx;
    }
}
