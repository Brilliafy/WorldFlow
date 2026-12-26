package com.cleanroommc.worldflow.pipeline.lighting;

/**
 * Mixin accessor implemented by {@code AlfheimLightingEngineMixin} on Alfheim's
 * {@code LightingEngine}. Allows {@link AlfheimThreadLocalLight} to mark worker-owned
 * engines unconditionally and reset all queues/state cleanly in {@code finally}.
 */
public interface IAlfheimEngineAccess {
    void worldflow$markWorkerOwned();
    void worldflow$resetState();
}
