package com.cleanroommc.worldflow;

import net.minecraftforge.fml.common.Loader;
import zone.rong.mixinbooter.ILateMixinLoader;

import java.util.ArrayList;
import java.util.List;

public class WorldFlowLateMixinLoader implements ILateMixinLoader {

    public static volatile List<String> LAST_LOADED_CONFIGS;

    @Override
    public List<String> getMixinConfigs() {
        List<String> configs = new ArrayList<>();
        configs.add("mixins.worldflow.json");
        if (Loader.isModLoaded("openterraingenerator")) {
            boolean flow = false;
            try {
                Class.forName("com.pg85.otg.OTGFlow", false, WorldFlowLateMixinLoader.class.getClassLoader());
                flow = true;
            } catch (Throwable ignored) {
            }
            if (!flow) {
                String msg = "[WorldFlow] Stock OpenTerrainGenerator 9.7 detected. WorldFlow requires OTG: Flow Edition / OTG-Flow (v9.7.1V or newer). Remove stock OpenTerrainGenerator-1.12.2-v9.7.jar and install OTG-Flow-1.12.2-v9.7.1V.jar.";
                com.cleanroommc.worldflow.WorldFlow.LOGGER.fatal(msg);
                throw new IllegalStateException(msg);
            }
            configs.add("mixins.worldflow.otg.json");
        }
        if (Loader.isModLoaded("dynamictrees")) {
            configs.add("mixins.worldflow.dynamictrees.json");
        }
        if (Loader.isModLoaded("nuclearcraft")) {
            configs.add("mixins.worldflow.nc.json");
        }
        if (Loader.isModLoaded("rltweaker") && Loader.isModLoaded("reccomplex")) {
            configs.add("mixins.worldflow.rltweaker.json");
        }
        if (Loader.isModLoaded("reccomplex")) {
            configs.add("mixins.worldflow.reccomplex.json");
        }
        if (Loader.isModLoaded("charm")) {
            configs.add("mixins.worldflow.charm.json");
        }
        if (Loader.isModLoaded("alfheim")) {
            configs.add("mixins.worldflow.alfheim.json");
        }
        if (Loader.isModLoaded("noisethreader")) {
            configs.add("mixins.worldflow.noisethreader.json");
        }
        if (Loader.isModLoaded("battletowers")) {
            configs.add("mixins.worldflow.battletowers.json");
        }
        if (Loader.isModLoaded("dldungeonsjbg")) {
            configs.add("mixins.worldflow.doomlike.json");
        }
        if (Loader.isModLoaded("universaltweaks")) {
            configs.add("mixins.worldflow.universaltweaks.json");
        }
        if (Loader.isModLoaded("lycanitesmobs")) {
            configs.add("mixins.worldflow.lycanites.json");
        }
        if (Loader.isModLoaded("iceandfire")) {
            configs.add("mixins.worldflow.iceandfire.json");
        }
        if (Loader.isModLoaded("dimstack")) {
            configs.add("mixins.worldflow.dimstack.json");
        }
        if (Loader.isModLoaded("betternether")) {
            configs.add("mixins.worldflow.betternether.json");
        }
        if (Loader.isModLoaded("snowrealmagic")) {
            configs.add("mixins.worldflow.snow.json");
        }
        if (Loader.isModLoaded("fancymenu")) {
            configs.add("mixins.worldflow.fancymenu.json");
        }
        if (Loader.isModLoaded("lostcities")) {
            configs.add("mixins.worldflow.lostcities.json");
        }
        if (Loader.isModLoaded("yungslaw")) {
            configs.add("mixins.worldflow.yungslaw.json");
        }
        if (Loader.isModLoaded("aether_legacy")) {
            configs.add("mixins.worldflow.aether.json");
        }
        if (Loader.isModLoaded("quark")) {
            configs.add("mixins.worldflow.quark.json");
        }
        if (Loader.isModLoaded("coralreef")) {
            configs.add("mixins.worldflow.coralreef.json");
        }
        if (Loader.isModLoaded("illagers_plus")) {
            configs.add("mixins.worldflow.illagers.json");
        }
        if (Loader.isModLoaded("bettercaves")) {
            configs.add("mixins.worldflow.bettercaves.json");
        }
        if (Loader.isModLoaded("bettermineshafts")) {
            configs.add("mixins.worldflow.bettermineshafts.json");
        }
        if (Loader.isModLoaded("arachnid")) {
            configs.add("mixins.worldflow.arachnid.json");
        }
        if (Loader.isModLoaded("srparasites")) {
            configs.add("mixins.worldflow.srp.json");
        }
        if (Loader.isModLoaded("sereneseasons")) {
            configs.add("mixins.worldflow.sereneseasons.json");
        }
        LAST_LOADED_CONFIGS = java.util.Collections.unmodifiableList(new ArrayList<>(configs));
        return configs;
    }
}
