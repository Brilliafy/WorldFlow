package com.cleanroommc.worldflow.mixin;

import net.minecraft.entity.Entity;
import net.minecraft.world.WorldServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Collection;

/** WorldServer overrides World.loadEntities without calling super; defer off-thread adds. */
@Mixin(WorldServer.class)
public abstract class WorldServerLoadEntitiesMixin {

    @Inject(method = "loadEntities", at = @At("HEAD"), cancellable = true)
    private void worldflow$deferOffThreadLoadEntities(Collection<Entity> entities, CallbackInfo ci) {
        WorldServer world = (WorldServer) (Object) this;
        if (entities == null) {
            return;
        }
        if (world.getMinecraftServer() != null && !world.getMinecraftServer().isCallingFromMinecraftThread()) {
            ci.cancel();
            ArrayList<Entity> copy = new ArrayList<>(entities);
            world.addScheduledTask(() -> world.loadEntities(copy));
        }
    }
}
