package com.cleanroommc.worldflow.pipeline.structure;

import com.cleanroommc.worldflow.WorldFlow;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.gen.structure.MapGenStructureData;
import net.minecraft.world.gen.structure.StructureStart;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serializes {@link StructureStart} NBT trees off-thread on the generating worker whenever
 * possible, so the server tick thread only performs a lightweight {@code writeInstance}
 * pointer insert. Falls back to deferred main-thread serialization if a mod structure throws
 * during off-thread NBT encoding.
 */
public final class StructureNbtStager {

    private static final Queue<Entry> QUEUE = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger PENDING = new AtomicInteger();

    private static final class Entry {
        final MapGenStructureData data;
        final NBTTagCompound prebuiltTag;
        final StructureStart fallbackStart;
        final int chunkX;
        final int chunkZ;

        Entry(MapGenStructureData data, NBTTagCompound prebuiltTag, StructureStart fallbackStart, int chunkX, int chunkZ) {
            this.data = data;
            this.prebuiltTag = prebuiltTag;
            this.fallbackStart = fallbackStart;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }
    }

    private StructureNbtStager() {
    }

    private static final int MAX_PENDING = 65536;
    private static final java.util.concurrent.atomic.AtomicLong LAST_HIGH_WARN_NANOS =
            new java.util.concurrent.atomic.AtomicLong();

    public static void stage(MapGenStructureData data, StructureStart start, int chunkX, int chunkZ) {
        if (data != null && start != null) {
            int pend = PENDING.get();
            if (pend >= MAX_PENDING) {
                // Never drop structure NBT (preserves single-threaded village/stronghold/mineshaft parity).
                long now = System.nanoTime();
                long prev = LAST_HIGH_WARN_NANOS.get();
                if (now - prev > 5_000_000_000L && LAST_HIGH_WARN_NANOS.compareAndSet(prev, now)) {
                    WorldFlow.LOGGER.warn("[WF-STAGER-HIGH] Structure NBT staging queue at {} (above {}); draining losslessly",
                            pend, MAX_PENDING);
                }
                if (data.isDirty()) {
                    // Best-effort inline drain only on server thread (PublishManager also ramps drain budget).
                    net.minecraft.server.MinecraftServer srv =
                            net.minecraftforge.fml.common.FMLCommonHandler.instance().getMinecraftServerInstance();
                    if (srv != null && srv.isCallingFromMinecraftThread()) {
                        drain(256);
                    }
                }
            }
            NBTTagCompound tag = null;
            StructureStart fallback = null;
            try {
                // Serialize on the worker thread while holding StructureStart monitor so
                // concurrent generateStructure iterator.remove() cannot CME.
                synchronized (start) {
                    tag = start.writeStructureComponentsToNBT(chunkX, chunkZ);
                }
            } catch (Throwable t) {
                fallback = start;
            }
            PENDING.incrementAndGet();
            QUEUE.add(new Entry(data, tag, fallback, chunkX, chunkZ));
        }
    }

    /** Stage 4 drain. Runs only on the server thread. */
    public static int drain(int budget) {
        int done = 0;
        Entry entry;
        while (done < budget && (entry = QUEUE.poll()) != null) {
            PENDING.updateAndGet(v -> v > 0 ? v - 1 : 0);
            try {
                NBTTagCompound tag = entry.prebuiltTag;
                if (tag == null) {
                    synchronized (entry.fallbackStart) {
                        tag = entry.fallbackStart.writeStructureComponentsToNBT(entry.chunkX, entry.chunkZ);
                    }
                }
                entry.data.writeInstance(tag, entry.chunkX, entry.chunkZ);
            } catch (Throwable t) {
                WorldFlow.LOGGER.warn("[WorldFlow] Deferred structure NBT write failed at [{}, {}]",
                        entry.chunkX, entry.chunkZ, t);
            }
            done++;
        }
        return done;
    }

    public static int pending() {
        return PENDING.get();
    }

    public static void clear() {
        QUEUE.clear();
        PENDING.set(0);
    }
}
