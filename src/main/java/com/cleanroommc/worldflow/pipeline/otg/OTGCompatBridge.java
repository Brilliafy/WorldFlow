package com.cleanroommc.worldflow.pipeline.otg;

import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.WorldServer;

/** Optional reflection bridge to OTG-Flow-only APIs (WorldFlow compiles against stock API too). */
public final class OTGCompatBridge {
    private static volatile Method fallInstantlyMethod;
    private static volatile boolean resolved;
    private static volatile boolean plotterResolved;
    private static volatile java.lang.reflect.Field plotterField;
    private static volatile Method isSpawnPlotReadyMethod;
    private static volatile Method ensureSpawnPlotMethod;
    private static final ConcurrentHashMap<WorldServer, Boolean> BO4_WORLD_CACHE = new ConcurrentHashMap<>();

    private OTGCompatBridge() {
    }

    public static boolean isFallInstantlyActive() {
        Method m = fallInstantlyMethod;
        if (!resolved) {
            resolve();
            m = fallInstantlyMethod;
        }
        if (m == null) {
            return false;
        }
        try {
            Object r = m.invoke(null);
            return Boolean.TRUE.equals(r);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static com.pg85.otg.forge.world.ForgeWorld getForgeWorld(WorldServer world) {
        if (world == null) return null;
        try {
            if (com.pg85.otg.OTG.getEngine() instanceof com.pg85.otg.forge.ForgeEngine) {
                return ((com.pg85.otg.forge.ForgeEngine) com.pg85.otg.OTG.getEngine()).getWorld(world);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static boolean isBo4World(WorldServer world) {
        if (world == null) return false;
        Boolean cached = BO4_WORLD_CACHE.get(world);
        if (cached != null) return cached;
        boolean bo4 = false;
        try {
            com.pg85.otg.forge.world.ForgeWorld fw = getForgeWorld(world);
            bo4 = fw != null && fw.isBo4Enabled();
        } catch (Throwable ignored) {
            bo4 = false;
        }
        BO4_WORLD_CACHE.put(world, bo4);
        return bo4;
    }

    public static void clearWorld(WorldServer world) {
        if (world != null) {
            BO4_WORLD_CACHE.remove(world);
        }
    }

    public static void clearWorldCaches() {
        BO4_WORLD_CACHE.clear();
    }

    public static boolean isSpawnPlotReady(WorldServer world) {
        if (world == null) return true;
        try {
            com.pg85.otg.forge.world.ForgeWorld fw = getForgeWorld(world);
            if (fw == null || !fw.isBo4Enabled()) return true;
            com.pg85.otg.customobjects.structures.CustomStructureCache cache = fw.getStructureCache();
            if (cache == null) return true;
            resolvePlotter();
            if (plotterField == null || isSpawnPlotReadyMethod == null) return true;
            Object plotter = plotterField.get(cache);
            if (plotter == null) return true;
            return Boolean.TRUE.equals(isSpawnPlotReadyMethod.invoke(plotter));
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static void ensureSpawnPlotOutsideRegionLock(WorldServer world) {
        if (world == null) return;
        try {
            com.pg85.otg.forge.world.ForgeWorld fw = getForgeWorld(world);
            if (fw == null || !fw.isBo4Enabled()) return;
            com.pg85.otg.customobjects.structures.CustomStructureCache cache = fw.getStructureCache();
            if (cache == null) return;
            resolvePlotter();
            if (plotterField == null || ensureSpawnPlotMethod == null) return;
            Object plotter = plotterField.get(cache);
            if (plotter == null) return;
            ensureSpawnPlotMethod.invoke(plotter, cache, fw);
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void resolvePlotter() {
        if (plotterResolved) return;
        plotterResolved = true;
        try {
            Class<?> cacheCls = Class.forName("com.pg85.otg.customobjects.structures.CustomStructureCache");
            java.lang.reflect.Field f = cacheCls.getDeclaredField("plotter");
            f.setAccessible(true);
            Class<?> plotterCls = Class.forName("com.pg85.otg.customobjects.structures.bo4.CustomStructurePlotter");
            Method readyM = plotterCls.getMethod("isSpawnPlotReady");
            Method ensureM = plotterCls.getMethod("ensureSpawnPlotOutsideRegionLock",
                    cacheCls, Class.forName("com.pg85.otg.common.LocalWorld"));
            plotterField = f;
            isSpawnPlotReadyMethod = readyM;
            ensureSpawnPlotMethod = ensureM;
        } catch (Throwable ignored) {
            plotterField = null;
            isSpawnPlotReadyMethod = null;
            ensureSpawnPlotMethod = null;
        }
    }

    private static synchronized void resolve() {
        if (resolved) return;
        resolved = true;
        try {
            Class<?> cls = Class.forName("com.pg85.otg.forge.generator.OTGChunkGenerator");
            fallInstantlyMethod = cls.getMethod("isFallInstantlyActive");
        } catch (Throwable ignored) {
            fallInstantlyMethod = null;
        }
    }
}
