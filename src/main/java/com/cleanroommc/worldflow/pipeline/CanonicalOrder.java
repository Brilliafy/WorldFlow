package com.cleanroommc.worldflow.pipeline;

/**
 * Stateless, approach-direction-invariant canonical total order over chunk coordinates
 * and cross-chunk writes. Used for LWW CRDT conflict resolution across blocks, staged
 * writes, and light deltas so parallel execution on 1..256+ cores always converges to
 * the exact same final state regardless of scheduling order or player walk direction.
 */
public final class CanonicalOrder {

    private CanonicalOrder() {
    }

    /** Signed lexicographic total order on {@code (cx, cz)}, matching {@link AsyncRegionLock#canonicalKey}. */
    public static long key(int cx, int cz) {
        return (((long) cx) << 32) | ((cz ^ Integer.MIN_VALUE) & 0xFFFFFFFFL);
    }

    /** Returns true iff {@code (rankA, seqA)} strictly wins over {@code (rankB, seqB)} (LWW). */
    public static boolean wins(long rankA, long seqA, long rankB, long seqB) {
        return rankA > rankB || (rankA == rankB && seqA >= seqB);
    }

    public static int compareCoords(int ax, int az, int bx, int bz) {
        int c = Integer.compare(ax, bx);
        return c != 0 ? c : Integer.compare(az, bz);
    }
}
