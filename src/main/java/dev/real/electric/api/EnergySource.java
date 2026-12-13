package dev.real.electric.api;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

public interface EnergySource {
    double voltage(ServerLevel level, BlockPos pos);
    double internalResistanceOhms();
}
