package com.cleanroommc.worldflow.pipeline.compat;

import greymerk.roguelike.worldgen.Coord;

import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Primitive-cursor iterator for Roguelike Dungeons' {@code RectSolid}, replacing
 * the stock iterator that copied and reallocated {@code Coord} objects on every step
 * and X/Z wrap. Standalone top-level class to avoid synthetic Mixin constructor params.
 */
public final class FastRectSolidIterator implements Iterator<Coord> {
    private final int minX;
    private final int minZ;
    private final int maxX;
    private final int maxY;
    private final int maxZ;
    private int x;
    private int y;
    private int z;

    public FastRectSolidIterator(Coord start, Coord end) {
        int sx = start.getX(), ex = end.getX();
        int sy = start.getY(), ey = end.getY();
        int sz = start.getZ(), ez = end.getZ();
        if (sx <= ex) {
            this.minX = sx;
            this.maxX = ex;
        } else {
            this.minX = ex;
            this.maxX = sx;
        }
        if (sy <= ey) {
            this.y = sy;
            this.maxY = ey;
        } else {
            this.y = ey;
            this.maxY = sy;
        }
        if (sz <= ez) {
            this.minZ = sz;
            this.maxZ = ez;
        } else {
            this.minZ = ez;
            this.maxZ = sz;
        }
        this.x = this.minX;
        this.z = this.minZ;
    }

    @Override
    public boolean hasNext() {
        return this.y <= this.maxY;
    }

    @Override
    public Coord next() {
        if (this.y > this.maxY) {
            throw new NoSuchElementException();
        }
        Coord out = new Coord(this.x, this.y, this.z);
        if (this.x < this.maxX) {
            this.x++;
        } else {
            this.x = this.minX;
            if (this.z < this.maxZ) {
                this.z++;
            } else {
                this.z = this.minZ;
                this.y++;
            }
        }
        return out;
    }

    @Override
    public void remove() {
        throw new UnsupportedOperationException();
    }
}
