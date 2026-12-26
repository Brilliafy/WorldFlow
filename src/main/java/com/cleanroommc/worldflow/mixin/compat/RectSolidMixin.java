package com.cleanroommc.worldflow.mixin.compat;

import com.cleanroommc.worldflow.pipeline.compat.FastRectSolidIterator;
import greymerk.roguelike.worldgen.Coord;
import greymerk.roguelike.worldgen.shapes.RectSolid;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Eliminates per-step {@code cursor.copy()} / wrap {@code new Coord(...)} allocations in
 * Roguelike Dungeons' {@code RectSolid.iterator()} and pre-sizes {@code get()}.
 */
@Mixin(value = RectSolid.class, remap = false)
public abstract class RectSolidMixin {

    @Shadow @Final private Coord start;
    @Shadow @Final private Coord end;

    /**
     * @author WorldFlow
     * @reason Use primitive-cursor FastRectSolidIterator (zero cursor copy/reset allocs).
     */
    @Overwrite
    public Iterator<Coord> iterator() {
        return new FastRectSolidIterator(this.start, this.end);
    }

    /**
     * @author WorldFlow
     * @reason Pre-size ArrayList to exact box volume and fill directly with primitive loops.
     */
    @Overwrite
    public List<Coord> get() {
        int minX = Math.min(this.start.getX(), this.end.getX());
        int maxX = Math.max(this.start.getX(), this.end.getX());
        int minY = Math.min(this.start.getY(), this.end.getY());
        int maxY = Math.max(this.start.getY(), this.end.getY());
        int minZ = Math.min(this.start.getZ(), this.end.getZ());
        int maxZ = Math.max(this.start.getZ(), this.end.getZ());
        int cap = (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
        ArrayList<Coord> out = new ArrayList<>(Math.max(0, cap));
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    out.add(new Coord(x, y, z));
                }
            }
        }
        return out;
    }
}
