package com.cleanroommc.worldflow.pipeline.otg;

import java.util.concurrent.ConcurrentHashMap;

/** World-scoped cache registry for old-OTG runtime mixins; cleared on world unload. */
public final class OtgCacheRegistry {
    private static final ConcurrentHashMap<Object, ConcurrentHashMap<Object, Object>> CACHES =
            new ConcurrentHashMap<>();

    private OtgCacheRegistry() {
    }

    public static ConcurrentHashMap<Object, Object> mapFor(Object owner) {
        return CACHES.computeIfAbsent(owner, k -> new ConcurrentHashMap<>());
    }

    public static void clearAll() {
        CACHES.clear();
    }
}
