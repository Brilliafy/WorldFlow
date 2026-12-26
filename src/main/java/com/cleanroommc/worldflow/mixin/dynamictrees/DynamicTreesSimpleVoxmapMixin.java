package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.ferreusveritas.dynamictrees.util.SimpleVoxmap;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Uses the precomputed {@code layerSize} field in {@code SimpleVoxmap} indexing and avoids
 * redundant {@code testBounds} / {@code getY} calls inside per-voxel get/set paths.
 */
@Mixin(value = SimpleVoxmap.class, remap = false)
public abstract class DynamicTreesSimpleVoxmapMixin {

    @Shadow @Final private byte[] data;
    @Shadow @Final private boolean[] touched;
    @Shadow @Final private int lenX;
    @Shadow @Final private int lenY;
    @Shadow @Final private int lenZ;
    @Shadow @Final private int layerSize;
    @Shadow BlockPos center;

    /**
     * @author WorldFlow
     * @reason Use precomputed layerSize instead of multiplying lenX * lenZ on every voxel.
     */
    @Overwrite
    private int calcPos(int x, int y, int z) {
        return y * this.layerSize + z * this.lenX + x;
    }

    /**
     * @author WorldFlow
     * @reason Inline layerSize indexing and single center-coord read.
     */
    @Overwrite
    public void setVoxel(int x, int y, int z, byte value) {
        int cy = y + this.center.getY();
        if (cy < 0 || cy >= this.lenY) {
            return;
        }
        int cx = x + this.center.getX();
        int cz = z + this.center.getZ();
        if (cx >= 0 && cx < this.lenX && cz >= 0 && cz < this.lenZ) {
            if (value != 0) {
                this.touched[cy] = true;
            }
            this.data[cy * this.layerSize + cz * this.lenX + cx] = value;
        }
    }

    /**
     * @author WorldFlow
     * @reason Inline layerSize indexing and single center-coord read.
     */
    @Overwrite
    public byte getVoxel(int x, int y, int z) {
        int cy = y + this.center.getY();
        if (cy < 0 || cy >= this.lenY || !this.touched[cy]) {
            return 0;
        }
        int cx = x + this.center.getX();
        int cz = z + this.center.getZ();
        return (cx >= 0 && cx < this.lenX && cz >= 0 && cz < this.lenZ)
                ? this.data[cy * this.layerSize + cz * this.lenX + cx] : 0;
    }
}
