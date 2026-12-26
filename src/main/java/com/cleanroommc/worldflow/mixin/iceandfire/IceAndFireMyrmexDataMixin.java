package com.cleanroommc.worldflow.mixin.iceandfire;

import com.github.alexthe666.iceandfire.entity.util.MyrmexHive;
import com.github.alexthe666.iceandfire.world.MyrmexWorldData;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Replaces MyrmexWorldData's unsynchronized {@code ArrayList}s with {@link CopyOnWriteArrayList}
 * so parallel workers reading {@code getNearestHive} never throw CME against hive creation or ticks.
 */
@Mixin(value = MyrmexWorldData.class, remap = false)
public abstract class IceAndFireMyrmexDataMixin {

    @Shadow
    @Final
    @Mutable
    private List<BlockPos> villagerPositionsList;

    @Shadow
    @Final
    @Mutable
    private List<MyrmexHive> hiveList;

    @Inject(method = {"<init>(Ljava/lang/String;)V", "<init>(Lnet/minecraft/world/World;)V"},
            at = @At("RETURN"), remap = false)
    private void worldflow$concurrentHiveLists(CallbackInfo ci) {
        this.villagerPositionsList = new CopyOnWriteArrayList<>();
        this.hiveList = new CopyOnWriteArrayList<>();
    }
}
