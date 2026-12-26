package com.cleanroommc.worldflow.mixin.lostcities;

import mcjty.lostcities.dimensions.world.LostCityChunkGenerator;
import mcjty.lostcities.dimensions.world.lost.City;
import mcjty.lostcities.dimensions.world.lost.cityassets.AssetRegistries;
import mcjty.lostcities.dimensions.world.lost.cityassets.PredefinedCity;
import mcjty.lostcities.varia.ChunkCoord;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Mixin(value = City.class, remap = false)
public abstract class CityMixin {

    @Shadow
    private static Map<ChunkCoord, PredefinedCity> predefinedCityMap;

    @Shadow
    private static Map<ChunkCoord, PredefinedCity.PredefinedBuilding> predefinedBuildingMap;

    @Shadow
    private static Map<ChunkCoord, PredefinedCity.PredefinedStreet> predefinedStreetMap;

    @Inject(method = "getPredefinedCity", at = @At("HEAD"))
    private static void worldflow$initCityMap(int chunkX, int chunkZ, LostCityChunkGenerator provider,
                                              CallbackInfoReturnable<PredefinedCity> cir) {
        if (predefinedCityMap == null) {
            synchronized (City.class) {
                if (predefinedCityMap == null) {
                    Map<ChunkCoord, PredefinedCity> map = new ConcurrentHashMap<>();
                    for (PredefinedCity city : AssetRegistries.PREDEFINED_CITIES.getIterable()) {
                        map.put(new ChunkCoord(city.getDimension(), city.getChunkX(), city.getChunkZ()), city);
                    }
                    predefinedCityMap = map;
                }
            }
        }
    }

    @Inject(method = "getPredefinedBuilding", at = @At("HEAD"))
    private static void worldflow$initBuildingMap(int chunkX, int chunkZ, LostCityChunkGenerator provider,
                                                  CallbackInfoReturnable<PredefinedCity.PredefinedBuilding> cir) {
        if (predefinedBuildingMap == null) {
            synchronized (City.class) {
                if (predefinedBuildingMap == null) {
                    Map<ChunkCoord, PredefinedCity.PredefinedBuilding> map = new ConcurrentHashMap<>();
                    for (PredefinedCity city : AssetRegistries.PREDEFINED_CITIES.getIterable()) {
                        for (PredefinedCity.PredefinedBuilding building : city.getPredefinedBuildings()) {
                            map.put(new ChunkCoord(city.getDimension(),
                                    city.getChunkX() + building.getRelChunkX(),
                                    city.getChunkZ() + building.getRelChunkZ()), building);
                        }
                    }
                    predefinedBuildingMap = map;
                }
            }
        }
    }

    @Inject(method = "getPredefinedStreet", at = @At("HEAD"))
    private static void worldflow$initStreetMap(int chunkX, int chunkZ, LostCityChunkGenerator provider,
                                                CallbackInfoReturnable<PredefinedCity.PredefinedStreet> cir) {
        if (predefinedStreetMap == null) {
            synchronized (City.class) {
                if (predefinedStreetMap == null) {
                    Map<ChunkCoord, PredefinedCity.PredefinedStreet> map = new ConcurrentHashMap<>();
                    for (PredefinedCity city : AssetRegistries.PREDEFINED_CITIES.getIterable()) {
                        for (PredefinedCity.PredefinedStreet street : city.getPredefinedStreets()) {
                            map.put(new ChunkCoord(city.getDimension(),
                                    city.getChunkX() + street.getRelChunkX(),
                                    city.getChunkZ() + street.getRelChunkZ()), street);
                        }
                    }
                    predefinedStreetMap = map;
                }
            }
        }
    }
}
