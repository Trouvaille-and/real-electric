package dev.real.electric.api;

import dev.real.electric.PowerGrid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

public final class ElectricApi {
    private ElectricApi() {}
    public static GridView gridAt(Level level, BlockPos pos) {
        return level instanceof ServerLevel server ? PowerGrid.read(server,pos) : GridView.EMPTY;
    }
    public static double voltage(Level level, BlockPos pos) { return gridAt(level,pos).voltage(); }
    public static double current(Level level, BlockPos pos) { return gridAt(level,pos).current(); }
    public static double powerW(Level level, BlockPos pos) { return gridAt(level,pos).powerW(); }
    public static double resistance(Level level, BlockPos a, BlockPos b) { return PowerGrid.linkResistance(level,a,b); }
    public static void addSink(ServerLevel level, BlockPos pos, double watts) { PowerGrid.sink(level,pos,watts); }
    public static void addSource(ServerLevel level, BlockPos pos, EnergySource source) { PowerGrid.source(level,pos,source); }
    @FunctionalInterface
    public interface ThermalSink {
        void injectJoules(ServerLevel level, BlockPos pos, double joules);
    }
    @FunctionalInterface
    public interface ConductivityProvider {
        double siemensPerMeter(ServerLevel level, BlockPos pos, net.minecraft.resources.ResourceLocation material);
    }
    public static void setThermalSink(ThermalSink sink) { PowerGrid.thermalSink = sink; }
    public static void setConductivityProvider(ConductivityProvider provider) { PowerGrid.conductivity = provider; }
}
