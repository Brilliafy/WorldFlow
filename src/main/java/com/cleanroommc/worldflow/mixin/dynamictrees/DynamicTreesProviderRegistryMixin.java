package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.cleanroommc.worldflow.pipeline.compat.DynamicTreesDiscCache;
import com.ferreusveritas.dynamictrees.api.worldgen.IPoissonDiscProvider;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.HashMap;
import java.util.Map;

/**
 * {@code getProvider} uses {@code HashMap.computeIfAbsent}, so two feature workers can
 * construct {@link com.ferreusveritas.dynamictrees.event.PoissonDiscProviderCreateEvent}
 * concurrently. That event constructor appends to a shared Forge {@code ListenerList}
 * child list, which then throws {@code ArrayIndexOutOfBoundsException} and aborts
 * DynamicTrees for the chunk.
 *
 * <p>Provider creation happens once per dimension; serializing it removes the race
 * with no hot-path cost.</p>
 */
@Mixin(targets = "com.ferreusveritas.dynamictrees.systems.poissondisc.PoissonDiscProviderUniversal", remap = false)
public class DynamicTreesProviderRegistryMixin {

    @Unique
    private static final Object WORLDFLOW_PROVIDER_CREATE_LOCK = new Object();

    @Unique
    private final ThreadLocal<Map<Integer, IPoissonDiscProvider>> worldflow$threadProviders =
            ThreadLocal.withInitial(HashMap::new);

    @Shadow
    protected IPoissonDiscProvider createCircleProvider(World world) {
        throw new AbstractMethodError();
    }

    /**
     * @author WorldFlow
     * @reason providers hold mutable HashMap/scratch state, so each worker owns its own;
     *         provider construction fires a Forge event mutating a shared ListenerList,
     *         so the one-time per-worker creation is serialized.
     */
    @Overwrite(remap = false)
    public IPoissonDiscProvider getProvider(World world) {
        DynamicTreesDiscCache.bindWorld(world);
        int dim = world.provider.getDimension();
        Map<Integer, IPoissonDiscProvider> local = this.worldflow$threadProviders.get();
        IPoissonDiscProvider provider = local.get(dim);
        if (provider != null) {
            return provider;
        }
        synchronized (WORLDFLOW_PROVIDER_CREATE_LOCK) {
            provider = local.get(dim);
            if (provider == null) {
                provider = this.createCircleProvider(world);
                local.put(dim, provider);
            }
        }
        return provider;
    }
}
