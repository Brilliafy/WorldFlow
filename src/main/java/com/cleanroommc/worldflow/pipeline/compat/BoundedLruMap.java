package com.cleanroommc.worldflow.pipeline.compat;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Simple bounded access-order {@link LinkedHashMap}. Standalone top-level class
 * to avoid synthetic Mixin constructor parameters.
 */
public final class BoundedLruMap<K, V> extends LinkedHashMap<K, V> {
    private final int maxEntries;

    public BoundedLruMap(int maxEntries) {
        super(Math.min(maxEntries, 256), 0.75f, true);
        this.maxEntries = maxEntries;
    }

    @Override
    protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
        return this.size() > this.maxEntries;
    }
}
