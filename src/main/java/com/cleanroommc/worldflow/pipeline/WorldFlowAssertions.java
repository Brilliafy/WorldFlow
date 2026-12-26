package com.cleanroommc.worldflow.pipeline;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;

/** Runtime invariant assertions (WF-ASSERT-*) gated for verification/stress runs. */
public final class WorldFlowAssertions {
    private WorldFlowAssertions() {}

    public static boolean enabled() {
        if (Boolean.getBoolean("worldflow.assertions")) return true;
        return ModConfig.CONCURRENCY != null && ModConfig.CONCURRENCY.enableRuntimeAssertions;
    }

    public static void check(boolean condition, String message) {
        if (!condition && enabled()) {
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("ASSERT_FAIL", "message", message,
                    "thread", Thread.currentThread().getName());
            IllegalStateException error = new IllegalStateException("[WF-ASSERT] " + message);
            WorldFlow.LOGGER.error(error.getMessage(), error);
            throw error;
        }
    }

    public static void checkCount(int value, String name) {
        check(value >= 0, name + " became negative: " + value);
    }
}
