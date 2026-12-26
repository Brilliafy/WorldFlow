package com.cleanroommc.worldflow.mixin.dynamictrees;

import com.ferreusveritas.dynamictrees.util.SimpleBitmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Arrays;

/**
 * DynamicTrees' SimpleBitmap keeps dstOffsety/srcOffsety/runH in static fields.
 * Those are per-call scratch values, so two feature workers overwrite each other's
 * offsets and index past the bitmap. Inlines local scratch variables (zero heap
 * allocation, replacing the previous per-call {@code int[3]}), hoists array refs out
 * of loops, and clears in place with {@link Arrays#fill}.
 */
@Mixin(targets = "com.ferreusveritas.dynamictrees.util.SimpleBitmap", remap = false)
public abstract class DynamicTreesBitmapMixin {

    @Shadow private int h;
    @Shadow private int w;
    @Shadow private int[] bits;
    @Shadow public boolean touched;

    @Shadow public abstract int[] getBits();

    /**
     * @author WorldFlow
     * @reason Clear backing array in place instead of allocating new int[this.h].
     */
    @Overwrite
    public SimpleBitmap clear() {
        Arrays.fill(this.bits, 0);
        this.touched = false;
        return (SimpleBitmap) (Object) this;
    }

    /**
     * @author WorldFlow
     * @reason Zero-alloc local scratch variables replacing racing static fields + hoisted array refs.
     */
    @Overwrite
    public boolean isColliding(int relX, int relY, SimpleBitmap src) {
        int srcW = src.getW();
        int srcH = src.getH();
        if (relX <= -srcW || relX >= this.w || relY <= -srcH || relY >= this.h
                || (!this.touched && !src.touched)) {
            return false;
        }
        int dst = relY >= 0 ? relY : 0;
        int srcOff = relY >= 0 ? 0 : -relY;
        int runH = Math.min(this.h - dst, Math.min(srcH, this.h - relY) - srcOff);
        int[] dstBits = this.bits;
        int[] srcBits = src.getBits();
        if (relX < 0) {
            int shift = -relX;
            while (runH-- > 0) {
                if ((dstBits[dst++] << shift & srcBits[srcOff++]) != 0) {
                    return true;
                }
            }
        } else {
            while (runH-- > 0) {
                if ((dstBits[dst++] & srcBits[srcOff++] << relX) != 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * @author WorldFlow
     * @reason Zero-alloc local scratch variables replacing racing static fields + hoisted array refs.
     */
    @Overwrite
    public void BlitOr(int relX, int relY, SimpleBitmap src) {
        int srcW = src.getW();
        int srcH = src.getH();
        if (relX <= -srcW || relX >= this.w || relY <= -srcH || relY >= this.h
                || (!this.touched && !src.touched)) {
            return;
        }
        int dst = relY >= 0 ? relY : 0;
        int srcOff = relY >= 0 ? 0 : -relY;
        int runH = Math.min(this.h - dst, Math.min(srcH, this.h - relY) - srcOff);
        int[] dstBits = this.bits;
        int[] srcBits = src.getBits();
        if (relX < 0) {
            int shift = -relX;
            while (runH-- > 0) {
                dstBits[dst++] |= srcBits[srcOff++] >>> shift;
            }
        } else {
            while (runH-- > 0) {
                dstBits[dst++] |= srcBits[srcOff++] << relX;
            }
        }
        this.touched = true;
    }

    /**
     * @author WorldFlow
     * @reason Zero-alloc local scratch variables replacing racing static fields + hoisted array refs.
     */
    @Overwrite
    public void BlitSub(int relX, int relY, SimpleBitmap src) {
        int srcW = src.getW();
        int srcH = src.getH();
        if (relX <= -srcW || relX >= this.w || relY <= -srcH || relY >= this.h
                || (!this.touched && !src.touched)) {
            return;
        }
        int dst = relY >= 0 ? relY : 0;
        int srcOff = relY >= 0 ? 0 : -relY;
        int runH = Math.min(this.h - dst, Math.min(srcH, this.h - relY) - srcOff);
        int[] dstBits = this.bits;
        int[] srcBits = src.getBits();
        if (relX < 0) {
            int shift = -relX;
            while (runH-- > 0) {
                dstBits[dst++] &= ~(srcBits[srcOff++] >>> shift);
            }
        } else {
            while (runH-- > 0) {
                dstBits[dst++] &= ~(srcBits[srcOff++] << relX);
            }
        }
        this.touched = true;
    }

    /**
     * @author WorldFlow
     * @reason Zero-alloc local scratch variables replacing racing static fields + hoisted array refs.
     */
    @Overwrite
    public void BlitAnd(int relX, int relY, SimpleBitmap src) {
        int srcW = src.getW();
        int srcH = src.getH();
        if (relX <= -srcW || relX >= this.w || relY <= -srcH || relY >= this.h
                || (!this.touched && !src.touched)) {
            return;
        }
        int dst = relY >= 0 ? relY : 0;
        int srcOff = relY >= 0 ? 0 : -relY;
        int runH = Math.min(this.h - dst, Math.min(srcH, this.h - relY) - srcOff);
        int[] dstBits = this.bits;
        int[] srcBits = src.getBits();
        if (relX < 0) {
            int shift = -relX;
            while (runH-- > 0) {
                dstBits[dst++] &= srcBits[srcOff++] >>> shift;
            }
        } else {
            while (runH-- > 0) {
                dstBits[dst++] &= ~(srcBits[srcOff++] << relX);
            }
        }
        this.touched = true;
    }
}
