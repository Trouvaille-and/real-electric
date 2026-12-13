package dev.real.electric;

import dev.real.electric.api.ElectricApi;
import dev.real.electric.api.EnergySource;
import dev.real.electric.api.GridView;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import com.mojang.logging.LogUtils;

public final class PowerGrid {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MAX_BLOCKS = 2048;
    private static final double LAMP_OHMS = 7.2;
    static final double[] RESISTANCES = {1, 5, 10, 25, 50, 100};
    private static final Map<ServerLevel, State> STATES = new WeakHashMap<>();
    public static volatile ElectricApi.ThermalSink thermalSink;
    public static volatile ElectricApi.ConductivityProvider conductivity;

    private static final class State {
        final Set<BlockPos> cranks = new HashSet<>();
        final Map<BlockPos, EnergySource> sources = new HashMap<>();
        final Map<BlockPos, Double> sinks = new HashMap<>();
        final Map<BlockPos, Heat> heat = new HashMap<>();
        final Map<BlockPos, GridView> readings = new HashMap<>();
        boolean warned;
        boolean numericWarning;
    }

    private record Heat(double kelvinAboveAmbient, long tick) {}
    private record Cell(BlockState state, GridBlock.Kind kind, int first, int second) {
        int terminal(Direction direction) {
            return kind.wire() || direction == state.getValue(GridBlock.FACING) ? first : second;
        }
    }
    private record Link(BlockPos a, BlockPos b, CircuitSolver.Branch branch, double halfA, double halfB) {}
    private record Device(CircuitSolver.Branch branch, GridBlock.Kind kind) {}

    private PowerGrid() {}

    private static State state(ServerLevel level) { return STATES.computeIfAbsent(level, ignored -> new State()); }

    public static void activate(ServerLevel level, BlockPos pos) { state(level).cranks.add(pos.immutable()); }

    public static void source(ServerLevel level, BlockPos pos, EnergySource source) {
        if (source == null) state(level).sources.remove(pos);
        else state(level).sources.put(pos.immutable(), source);
    }

    public static void sink(ServerLevel level, BlockPos pos, double watts) {
        if (!Double.isFinite(watts) || watts <= 0) state(level).sinks.remove(pos);
        else state(level).sinks.put(pos.immutable(), Math.min(watts, 100_000));
    }

    public static GridView read(ServerLevel level, BlockPos pos) {
        State state = STATES.get(level);
        return state == null ? GridView.EMPTY : state.readings.getOrDefault(pos, GridView.EMPTY);
    }

    private static double halfResistance(Level level, BlockPos pos, GridBlock.Kind kind) {
        if (!kind.wire()) return 0;
        boolean iron = kind == GridBlock.Kind.IRON;
        double rho = iron ? 1e-7 : 1.68e-8;
        double area = kind == GridBlock.Kind.THIN ? 0.25e-6 : 1e-6;
        var provider = conductivity;
        if (provider != null && level instanceof ServerLevel server) {
            double value = provider.siemensPerMeter(server, pos, ResourceLocation.fromNamespaceAndPath("real", iron ? "iron" : "copper"));
            if (Double.isFinite(value) && value > 0) rho = 1 / value;
        }
        return Math.max(0.00005, Math.min(1000, rho / area / 2));
    }

    public static double linkResistance(Level level, BlockPos a, BlockPos b) {
        if (!level.hasChunkAt(a) || !level.hasChunkAt(b)) return Double.POSITIVE_INFINITY;
        Direction face = Direction.fromDelta(b.getX()-a.getX(), b.getY()-a.getY(), b.getZ()-a.getZ());
        if (face == null) return Double.POSITIVE_INFINITY;
        BlockState aState = level.getBlockState(a), bState = level.getBlockState(b);
        if (!GridBlock.connects(aState,face) || !GridBlock.connects(bState,face.getOpposite())) return Double.POSITIVE_INFINITY;
        return Math.max(0.0001, halfResistance(level,a,((GridBlock)aState.getBlock()).kind)
                + halfResistance(level,b,((GridBlock)bState.getBlock()).kind));
    }

    static void tick(ServerLevel level) {
        State state = STATES.get(level);
        if (state == null) return;
        if (state.cranks.isEmpty() && state.sources.isEmpty() && state.readings.isEmpty() && state.heat.isEmpty()) return;
        Set<BlockPos> old = new HashSet<>(state.readings.keySet());
        state.readings.clear();
        var sources = new HashSet<>(state.cranks);
        sources.addAll(state.sources.keySet());
        var visited = new HashSet<BlockPos>();
        sources.stream().sorted().forEach(pos -> {
            if (level.hasChunkAt(pos) && visited.add(pos)) solve(level, state, pos, visited);
        });
        state.cranks.removeIf(pos -> !level.hasChunkAt(pos) || !(level.getBlockState(pos).getBlock() instanceof GridBlock block)
                || block.kind != GridBlock.Kind.GENERATOR || level.getBlockState(pos).getValue(GridBlock.LEVEL) == 0);
        old.removeAll(state.readings.keySet());
        for (BlockPos pos : old) {
            if (!level.hasChunkAt(pos)) continue;
            BlockState block = level.getBlockState(pos);
            if (block.getBlock() instanceof GridBlock device && device.kind == GridBlock.Kind.LAMP && block.getValue(GridBlock.LEVEL) > 0)
                level.setBlock(pos,block.setValue(GridBlock.LEVEL,0),Block.UPDATE_CLIENTS);
        }
        state.heat.entrySet().removeIf(entry -> {
            if (level.getGameTime() - entry.getValue().tick < 100) return false;
            BlockPos pos = entry.getKey();
            if (level.hasChunkAt(pos)) {
                BlockState block = level.getBlockState(pos);
                if (block.getBlock() instanceof GridBlock device && device.kind.wire() && block.getValue(GridBlock.HOT)) {
                    level.setBlock(pos,block.setValue(GridBlock.HOT,false),Block.UPDATE_CLIENTS);
                }
            }
            return true;
        });
    }

    private static void solve(ServerLevel level, State state, BlockPos seed, Set<BlockPos> visited) {
        var todo = new ArrayDeque<BlockPos>();
        var cells = new LinkedHashMap<BlockPos, Cell>();
        todo.add(seed);
        int nodes = 0;
        while (!todo.isEmpty()) {
            BlockPos pos = todo.removeFirst();
            BlockState block = level.getBlockState(pos);
            if (!(block.getBlock() instanceof GridBlock gridBlock)) continue;
            if (cells.size() == MAX_BLOCKS) {
                if (!state.warned) LOGGER.warn("REAL electrical component exceeded {} blocks at {}; processing a bounded region", MAX_BLOCKS, seed);
                state.warned = true;
                break;
            }
            var kind = gridBlock.kind;
            int first = nodes++;
            int second = kind.wire() ? first : nodes++;
            cells.put(pos,new Cell(block,kind,first,second));
            for (Direction dir : Direction.values()) {
                if (!GridBlock.connects(block,dir)) continue;
                BlockPos next = pos.relative(dir);
                if (!visited.contains(next) && level.hasChunkAt(next) && GridBlock.connects(level.getBlockState(next),dir.getOpposite())) {
                    visited.add(next);
                    todo.addLast(next);
                }
            }
        }
        if (cells.isEmpty()) return;

        List<CircuitSolver.Branch> branches = new ArrayList<>();
        List<Link> links = new ArrayList<>();
        Map<BlockPos,Device> devices = new HashMap<>();
        Map<BlockPos, Double> halves = new HashMap<>();
        for (var entry : cells.entrySet()) halves.put(entry.getKey(),halfResistance(level,entry.getKey(),entry.getValue().kind));
        int reference = -1;
        for (var entry : cells.entrySet()) {
            BlockPos pos = entry.getKey();
            Cell cell = entry.getValue();
            for (Direction dir : Direction.values()) {
                BlockPos next = pos.relative(dir);
                Cell other = cells.get(next);
                if (other == null || other.first <= cell.first || !GridBlock.connects(cell.state,dir)
                        || !GridBlock.connects(other.state,dir.getOpposite())) continue;
                double halfA = halves.get(pos), halfB = halves.get(next);
                var branch = new CircuitSolver.Branch(cell.terminal(dir),other.terminal(dir.getOpposite()),Math.max(0.0001,halfA+halfB),0);
                branches.add(branch);
                links.add(new Link(pos,next,branch,halfA,halfB));
            }
            if (cell.kind.wire()) continue;
            CircuitSolver.Branch device = device(level,state,pos,cell);
            if (device != null) {
                if (reference < 0 && device.emf() != 0) reference = cell.second;
                branches.add(device);
                devices.put(pos,new Device(device,cell.kind));
            }
            double watts = state.sinks.getOrDefault(pos,0.0);
            if (watts > 0) branches.add(new CircuitSolver.Branch(cell.first,cell.second,144/watts,0));
        }
        if (reference < 0) reference = 0;
        branches.add(new CircuitSolver.Branch(reference,-1,1,0));
        double[] voltage;
        try {
            voltage = CircuitSolver.solve(nodes,branches);
        } catch (ArithmeticException | IllegalArgumentException failure) {
            if (!state.numericWarning) {
                LOGGER.warn("REAL electrical component at {} disconnected: {}",seed,failure.getMessage());
                state.numericWarning = true;
            }
            return;
        }
        Map<BlockPos,Double> heatW = new HashMap<>(), current = new HashMap<>();
        for (Link link : links) {
            double amps = amps(link.branch,voltage);
            current.merge(link.a,Math.abs(amps),Double::sum);
            current.merge(link.b,Math.abs(amps),Double::sum);
            heatW.merge(link.a,amps*amps*link.halfA,Double::sum);
            heatW.merge(link.b,amps*amps*link.halfB,Double::sum);
        }
        BlockPos shortWire = null;
        double shortCurrent = 50;
        for (var entry : cells.entrySet()) {
            BlockPos pos = entry.getKey();
            Cell cell = entry.getValue();
            double volts = Math.abs(voltage[cell.first] - voltage[cell.kind.wire() ? reference : cell.second]);
            Device device = devices.get(pos);
            double amps = device == null ? current.getOrDefault(pos,0.0)/2 : Math.abs(amps(device.branch,voltage));
            double watts = cell.kind.wire() ? heatW.getOrDefault(pos,0.0) : volts * amps;
            state.readings.put(pos,new GridView(cells.size(),nodes,volts,amps,watts));
            if (cell.kind == GridBlock.Kind.LAMP) {
                if (volts > 24) level.destroyBlock(pos,false);
                else {
                    int light = (int)Math.min(15,Math.round(15*watts/20));
                    if (cell.state.getValue(GridBlock.LEVEL) != light) level.setBlock(pos,cell.state.setValue(GridBlock.LEVEL,light),Block.UPDATE_CLIENTS);
                }
            } else if (cell.kind == GridBlock.Kind.FUSE && amps > 5) {
                burn(level,pos);
            } else if (cell.kind.wire()) {
                heat(level,state,pos,cell,amps,watts);
                if (amps > shortCurrent) {
                    shortCurrent = amps;
                    shortWire = pos;
                }
            }
        }
        if (shortWire != null && level.getBlockState(shortWire).getBlock() instanceof GridBlock) burn(level,shortWire);
    }

    private static CircuitSolver.Branch device(ServerLevel level, State state, BlockPos pos, Cell cell) {
        EnergySource source = state.sources.get(pos);
        if (source != null) {
            double volts = source.voltage(level,pos), ohms = source.internalResistanceOhms();
            if (Double.isFinite(volts) && Double.isFinite(ohms) && ohms > 0)
                return new CircuitSolver.Branch(cell.first,cell.second,Math.max(0.0001,ohms),Math.clamp(volts,-1000,1000));
        }
        double r = switch (cell.kind) {
            case GENERATOR -> 0.5;
            case SWITCH -> cell.state.getValue(GridBlock.ACTIVE) ? 0.01 : Double.POSITIVE_INFINITY;
            case LAMP -> LAMP_OHMS;
            case RESISTOR -> RESISTANCES[cell.state.getValue(GridBlock.LEVEL) % RESISTANCES.length];
            case FUSE -> 0.02;
            default -> Double.POSITIVE_INFINITY;
        };
        if (!Double.isFinite(r)) return null;
        double emf = cell.kind == GridBlock.Kind.GENERATOR ? 2 * cell.state.getValue(GridBlock.LEVEL) : 0;
        return new CircuitSolver.Branch(cell.first,cell.second,r,emf);
    }

    private static double amps(CircuitSolver.Branch branch, double[] voltage) {
        return (voltage[branch.a()] - (branch.b() < 0 ? 0 : voltage[branch.b()]) - branch.emf()) / branch.ohms();
    }

    private static void heat(ServerLevel level, State state, BlockPos pos, Cell cell, double amps, double watts) {
        Heat prior = state.heat.get(pos);
        if (watts < 0.000001 && prior == null && !cell.state.getValue(GridBlock.HOT)) return;
        long tick = level.getGameTime();
        double extra = prior == null ? 0 : prior.kelvinAboveAmbient * Math.pow(0.985,tick-prior.tick);
        double joules = watts / 4;
        // A small contact mass models local failure at terminals before the entire wire warms.
        extra += joules / (cell.kind == GridBlock.Kind.THIN ? 0.12 : 0.35);
        if (amps > 15) extra += (amps - 15) * 8;
        var thermal = thermalSink;
        if (joules > 0 && thermal != null) thermal.injectJoules(level,pos,joules);
        if (extra >= 280) {
            state.heat.remove(pos);
            burn(level,pos);
        } else {
            if (extra > 0.1) state.heat.put(pos,new Heat(extra,tick));
            else state.heat.remove(pos);
            boolean hot = extra >= 180;
            if (cell.state.getValue(GridBlock.HOT) != hot) level.setBlock(pos,cell.state.setValue(GridBlock.HOT,hot),Block.UPDATE_CLIENTS);
        }
    }

    private static void burn(ServerLevel level, BlockPos pos) {
        level.destroyBlock(pos,false);
        Block.popResource(level,pos,new ItemStack(RealElectric.burntWire()));
        level.sendParticles(ParticleTypes.SMOKE,pos.getX()+0.5,pos.getY()+0.5,pos.getZ()+0.5,8,0.15,0.15,0.15,0.03);
    }
}
