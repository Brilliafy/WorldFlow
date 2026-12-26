package com.cleanroommc.worldflow.pipeline.otg;

import com.pg85.otg.customobjects.structures.bo4.BO4CustomStructure;
import com.pg85.otg.util.ChunkCoordinate;

/** Atomic claim of a plotted BO4 chunk so two feature workers never spawn it twice. */
public interface WorldFlowStructureClaim {
    BO4CustomStructure worldflow$claimStructure(ChunkCoordinate coord);
}
