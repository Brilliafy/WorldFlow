package com.cleanroommc.worldflow.mixin.srp;

import com.cleanroommc.worldflow.pipeline.compat.srp.SrpScratch;

import com.dhanantry.scapeandrunparasites.init.SRPBlocks;
import com.dhanantry.scapeandrunparasites.world.SRPWorldData;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.storage.WorldSavedData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;

/**
 * Adds primitive int[] mirrors for SRPWorldData's parasite node arrays to eliminate
 * boxed Integer unboxing in hot distance/age scans, and fixes the forward-loop removal
 * skip bug in checkHeartExistance.
 */
@Mixin(value = SRPWorldData.class, remap = false)
public abstract class SRPWorldDataMixin extends WorldSavedData {

    @Shadow private ArrayList<Integer> nodeX;
    @Shadow private ArrayList<Integer> nodeY;
    @Shadow private ArrayList<Integer> nodeZ;
    @Shadow private ArrayList<Integer> nodeA;

    @Shadow public abstract boolean removeNode(int x, int y, int z);
    @Shadow public abstract int getDistanceSpreadByAge(int age, boolean sq);
    @Shadow public abstract int getDistanceEffectByAge(int age, boolean sq);
    @Shadow private int convertDayToAgeNode(int currentDay, int nodeBirthday) { return 1; }

    @Unique private int[] wf$nx;
    @Unique private int[] wf$ny;
    @Unique private int[] wf$nz;
    @Unique private int[] wf$na;
    @Unique private boolean wf$nodesDirty = true;

    public SRPWorldDataMixin(String name) {
        super(name);
    }

    @Unique
    private void wf$ensureNodes() {
        int n = this.nodeX.size();
        if (!this.wf$nodesDirty && this.wf$nx != null && this.wf$nx.length == n) {
            return;
        }
        int[] x = new int[n];
        int[] y = new int[n];
        int[] z = new int[n];
        int[] a = new int[n];
        for (int i = 0; i < n; i++) {
            x[i] = this.nodeX.get(i).intValue();
            y[i] = this.nodeY.get(i).intValue();
            z[i] = this.nodeZ.get(i).intValue();
            a[i] = this.nodeA.get(i).intValue();
        }
        this.wf$nx = x;
        this.wf$ny = y;
        this.wf$nz = z;
        this.wf$na = a;
        this.wf$nodesDirty = false;
    }

    @Inject(method = "func_76184_a", at = @At("RETURN"), remap = false)
    private void wf$onRead(NBTTagCompound compound, CallbackInfo ci) {
        this.wf$nodesDirty = true;
    }

    @Inject(method = "clearNodeList", at = @At("RETURN"))
    private void wf$onClear(CallbackInfo ci) {
        this.wf$nodesDirty = true;
    }

    @Inject(method = "setNode", at = @At("RETURN"))
    private void wf$onSetNode(int x, int y, int z, CallbackInfoReturnable<Integer> cir) {
        this.wf$nodesDirty = true;
    }

    @Inject(method = "removeNode", at = @At("RETURN"))
    private void wf$onRemoveNode(int x, int y, int z, CallbackInfoReturnable<Boolean> cir) {
        this.wf$nodesDirty = true;
    }

    /**
     * @author WorldFlow
     * @reason Primitive int[] mirror scan avoids boxed Integer unboxing on every node.
     */
    @Overwrite
    public int isInRangeOfHeart(BlockPos pos, double distance) {
        int size = this.nodeX.size();
        if (size == 0) return -1;
        wf$ensureNodes();
        int[] nx = this.wf$nx, ny = this.wf$ny, nz = this.wf$nz;
        double d = distance + 1.0;
        double limitSq = d * d;
        double px = pos.getX();
        double py = pos.getY();
        double pz = pos.getZ();
        for (int i = 0; i < size; i++) {
            double dx = nx[i] - px;
            double dy = ny[i] - py;
            double dz = nz[i] - pz;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq < limitSq) {
                return (int) distSq;
            }
        }
        return -1;
    }

    /**
     * @author WorldFlow
     * @reason Primitive int[] mirror scan avoids boxed Integer unboxing on every crop/tree/spread check.
     */
    @Overwrite
    public int nearestHeartAge(BlockPos pos, boolean spread, int currentDay) {
        int size = this.nodeX.size();
        if (size == 0) return -1;
        wf$ensureNodes();
        int[] nx = this.wf$nx, ny = this.wf$ny, nz = this.wf$nz, na = this.wf$na;
        double px = pos.getX();
        double py = pos.getY();
        double pz = pos.getZ();
        int heart = -1;
        double distance = -1.0;
        for (int i = 0; i < size; i++) {
            double dx = nx[i] - px;
            double dy = ny[i] - py;
            double dz = nz[i] - pz;
            double distSq = dx * dx + dy * dy + dz * dz;
            int currentAge = this.convertDayToAgeNode(currentDay, na[i]);
            int ageDist = spread ? this.getDistanceSpreadByAge(currentAge, true) : this.getDistanceEffectByAge(currentAge, true);
            if (distSq <= (double) ageDist) {
                if (distance == -1.0 || distance <= distSq) {
                    heart = currentAge;
                    distance = distSq;
                }
            }
        }
        return heart;
    }

    /**
     * @author WorldFlow
     * @reason Fixes forward-loop removal skipping the next node, reuses MutableBlockPos, marks mirror dirty.
     */
    @Overwrite
    public void checkHeartExistance(World worldIn) {
        BlockPos.MutableBlockPos mpos = SrpScratch.MUTABLE_POS.get();
        boolean changed = false;
        for (int i = this.nodeX.size() - 1; i >= 0; i--) {
            int x = this.nodeX.get(i).intValue();
            int y = this.nodeY.get(i).intValue();
            int z = this.nodeZ.get(i).intValue();
            mpos.setPos(x, y, z);
            if (!worldIn.isAreaLoaded(mpos, 3)) continue;
            if (worldIn.getBlockState(mpos).getBlock() != SRPBlocks.BiomeHeart) {
                this.removeNode(x, y, z);
                changed = true;
                continue;
            }
            this.nodeA.set(i, this.nodeA.get(i).intValue() + 1);
            changed = true;
        }
        if (changed) {
            this.wf$nodesDirty = true;
        }
    }
}
