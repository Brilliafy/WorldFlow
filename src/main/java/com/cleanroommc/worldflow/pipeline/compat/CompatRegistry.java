package com.cleanroommc.worldflow.pipeline.compat;

import com.cleanroommc.worldflow.config.ModConfig;
import net.minecraftforge.fml.common.IWorldGenerator;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry mapping world generators and event listeners to thread-safety levels.
 * Guarantees that mod generators run in the correct environment (parallel, serialized, or main-thread).
 */
public class CompatRegistry {

    public static final CompatRegistry INSTANCE = new CompatRegistry();

    private final Map<String, GeneratorSafetyLevel> classRules = new ConcurrentHashMap<>();
    private final Map<String, GeneratorSafetyLevel> packageRules = new ConcurrentHashMap<>();
    private final Map<Class<?>, GeneratorSafetyLevel> resolvedCache = new ConcurrentHashMap<>();

    private CompatRegistry() {
        initDefaults();
    }

    private void initDefaults() {
        // Parallel safe: standard vanilla-style decorators, ores, and flora
        registerPackage("net.minecraft.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("cofh.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("forestry.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("biomesoplenty.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("svenhjol.charm.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("snownee.snow.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("artifacts.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.sofodev.armorplus.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("cd4017be.dimstack.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.lycanitesmobs.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("mod.mcreator.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("atomicstryker.infernalmobs.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("rustic.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("defiledlands.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.shinoow.defiledlands.", GeneratorSafetyLevel.PARALLEL_SAFE);

        // All 51 concrete IWorldGenerator classes in RLCraft Dregora have been bytecode-scanned
        // (docs/multithreading/audit/FULL_47_JAR_SCAN.md) and shimmed where stateful:
        registerPackage("com.pg85.otg.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("ivorius.reccomplex.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.charles445.rltweaker.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("battletowers.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("atomicstryker.battletowers.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("greymerk.roguelike.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.github.fnar.roguelike.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("jaredbgreat.dldungeons.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.github.alexthe666.iceandfire.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.gildedgames.the_aether.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("vazkii.quark.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.ferreusveritas.dynamictrees.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("maxhyper.dynamictreestheaether.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.dhanantry.scapeandrunparasites.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("energon.srpextra.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("net.blay09.mods.waystones.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.Fishmod.mod_LavaCow.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("primetoxinz.coralreef.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.litewolf101.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.brilliafy.magicstorage.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.brilliafy.mosontweaker.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.chaosthedude.realistictorches.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("net.silentchaos512.lib.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.yungnickyoung.minecraft.yungslaw.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.thesmiley7.arachnid.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("com.alcatrazescapee.notreepunching.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("nc.worldgen.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("shadows.deadly.gen.", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerPackage("dungeonmobs.", GeneratorSafetyLevel.SERIALIZE);
        registerPackage("com.bobmowzie.mowziesmobs.", GeneratorSafetyLevel.SERIALIZE);

        // Quark & SRP generators (all 51 audited clean or shimmed above)
        registerClass("ClayGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("vazkii.quark.world.world.ClayGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("BasaltGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("vazkii.quark.world.world.BasaltGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("BiotiteGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("vazkii.quark.world.world.BiotiteGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("SpeleothemGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("vazkii.quark.world.world.SpeleothemGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("SmokerGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("vazkii.quark.world.world.SmokerGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("MonsterBoxGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("vazkii.quark.world.world.MonsterBoxGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("FairyRingGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("vazkii.quark.world.world.FairyRingGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("PirateShipGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("vazkii.quark.world.world.PirateShipGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("WorldGenCustomStructures", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("com.dhanantry.scapeandrunparasites.world.gen.WorldGenCustomStructures", GeneratorSafetyLevel.PARALLEL_SAFE);

        // Audited from live SERGEN_ENQ telemetry (DregoraRLw11):
        // - OreGenHandler: immutable generators list after init, WorldGenMinable only
        // - SHWorldGenerator: stateless WorldGenMinable over Config + world.getSpawnPoint()
        // - ElementsWorldeditItemsMod: MCreator no-op generateWorld loop
        registerClass("cd4017be.api.recipes.OreGenHandler", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("net.silentchaos512.scalinghealth.world.SHWorldGenerator", GeneratorSafetyLevel.PARALLEL_SAFE);
        registerClass("net.esplat.worldedititems.ElementsWorldeditItemsMod", GeneratorSafetyLevel.PARALLEL_SAFE);
    }

    public void registerPackage(String pkgPrefix, GeneratorSafetyLevel level) {
        this.packageRules.put(pkgPrefix, level);
        this.resolvedCache.clear();
    }

    public void registerClass(String className, GeneratorSafetyLevel level) {
        this.classRules.put(className, level);
        this.resolvedCache.clear();
    }

    public GeneratorSafetyLevel getSafetyLevel(Object generator) {
        if (generator == null) {
            return GeneratorSafetyLevel.PARALLEL_SAFE;
        }
        Class<?> clazz = generator.getClass();
        GeneratorSafetyLevel cached = this.resolvedCache.get(clazz);
        if (cached != null) {
            return cached;
        }

        GeneratorSafetyLevel level = resolveSafetyLevel(clazz.getName(), generator instanceof IWorldGenerator);
        this.resolvedCache.put(clazz, level);
        return level;
    }

    private GeneratorSafetyLevel resolveSafetyLevel(String className, boolean isWorldGen) {
        // 1. Direct class match
        GeneratorSafetyLevel direct = this.classRules.get(className);
        if (direct != null) {
            return direct;
        }

        // 2. Simple class name or inner class name match
        String simpleName = className.substring(className.lastIndexOf('.') + 1);
        int dollarIndex = simpleName.lastIndexOf('$');
        if (dollarIndex >= 0) {
            GeneratorSafetyLevel outer = this.classRules.get(simpleName.substring(0, dollarIndex));
            if (outer != null) return outer;
            GeneratorSafetyLevel inner = this.classRules.get(simpleName.substring(dollarIndex + 1));
            if (inner != null) return inner;
        } else {
            GeneratorSafetyLevel simple = this.classRules.get(simpleName);
            if (simple != null) return simple;
        }

        // 3. Package prefix match
        for (Map.Entry<String, GeneratorSafetyLevel> entry : this.packageRules.entrySet()) {
            if (className.startsWith(entry.getKey())) {
                return entry.getValue();
            }
        }

        // 3. User config overrides
        if (ModConfig.CONCURRENCY != null) {
            if (ModConfig.CONCURRENCY.unsafeGenerators != null) {
                for (String pattern : ModConfig.CONCURRENCY.unsafeGenerators) {
                    if (!pattern.isEmpty() && className.contains(pattern)) {
                        return GeneratorSafetyLevel.UNSAFE;
                    }
                }
            }
            if (ModConfig.CONCURRENCY.serializedGenerators != null) {
                for (String pattern : ModConfig.CONCURRENCY.serializedGenerators) {
                    if (!pattern.isEmpty() && className.contains(pattern)) {
                        return GeneratorSafetyLevel.SERIALIZE;
                    }
                }
            }
            if (ModConfig.CONCURRENCY.parallelSafeGenerators != null) {
                for (String pattern : ModConfig.CONCURRENCY.parallelSafeGenerators) {
                    if (!pattern.isEmpty() && className.contains(pattern)) {
                        return GeneratorSafetyLevel.PARALLEL_SAFE;
                    }
                }
            }
        }

        // Safety-first default: any mod world generator that is not explicitly whitelisted
        // as parallel-safe is serialized. Unknown mods routinely keep shared maps, global
        // RNG state or cached chunk references that are not thread-safe.
        boolean serializeUnknown = ModConfig.CONCURRENCY == null
                || ModConfig.CONCURRENCY.serializeUnknownGenerators;
        return isWorldGen && serializeUnknown
                ? GeneratorSafetyLevel.SERIALIZE
                : GeneratorSafetyLevel.PARALLEL_SAFE;
    }
}
