package dev.real.electric;

import java.util.Locale;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

final class GridBlock extends Block {
    enum Kind {
        COPPER("copper_wire"), THIN("thin_copper_wire"), IRON("iron_wire"),
        GENERATOR("hand_crank"), SWITCH("switch"), LAMP("bulb"),
        RESISTOR("resistor"), FUSE("fuse");
        final String id;
        Kind(String id) { this.id = id; }
        boolean wire() { return this == COPPER || this == THIN || this == IRON; }
    }

    static final DirectionProperty FACING = BlockStateProperties.FACING;
    static final IntegerProperty LEVEL = IntegerProperty.create("output", 0, 15);
    static final BooleanProperty ACTIVE = BlockStateProperties.POWERED;
    static final BooleanProperty HOT = BooleanProperty.create("hot");
    private static final VoxelShape WIRE_SHAPE = cross(2);
    private static final VoxelShape THIN_SHAPE = cross(1);
    final Kind kind;

    GridBlock(Kind kind, Properties props) {
        super(props);
        this.kind = kind;
        registerDefaultState(defaultBlockState().setValue(FACING, Direction.NORTH)
                .setValue(LEVEL, 0).setValue(ACTIVE, false).setValue(HOT, false));
    }

    @Override protected MapCodec<? extends Block> codec() {
        return simpleCodec(properties -> new GridBlock(kind, properties));
    }

    @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING, LEVEL, ACTIVE, HOT);
    }

    private static VoxelShape cross(int radius) {
        double low = 8 - radius, high = 8 + radius;
        return Shapes.or(Block.box(0,low,low,16,high,high), Block.box(low,0,low,high,16,high),
                Block.box(low,low,0,high,high,16));
    }

    @Override protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        if (!kind.wire()) return super.getShape(state,level,pos,context);
        return kind == Kind.THIN ? THIN_SHAPE : WIRE_SHAPE;
    }

    @Override public BlockState getStateForPlacement(BlockPlaceContext context) {
        return defaultBlockState().setValue(FACING, context.getClickedFace());
    }

    static boolean connects(BlockState state, Direction face) {
        if (!(state.getBlock() instanceof GridBlock block)) return false;
        Direction axis = state.getValue(FACING);
        return block.kind.wire() || face == axis || face == axis.getOpposite();
    }

    @Override protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (kind != Kind.GENERATOR && kind != Kind.SWITCH && kind != Kind.RESISTOR) return InteractionResult.PASS;
        if (level instanceof ServerLevel server) {
            if (kind == Kind.SWITCH) {
                level.setBlock(pos, state.cycle(ACTIVE), Block.UPDATE_ALL);
                player.displayClientMessage(Component.translatable(state.getValue(ACTIVE) ? "real_electric.open" : "real_electric.closed"),true);
            } else if (kind == Kind.RESISTOR) {
                int step = (state.getValue(LEVEL) + 1) % PowerGrid.RESISTANCES.length;
                level.setBlock(pos, state.setValue(LEVEL, step), Block.UPDATE_ALL);
                player.displayClientMessage(Component.translatable("real_electric.ohms",
                        String.format(Locale.ROOT, "%.0f", PowerGrid.RESISTANCES[step])),true);
            } else {
                if (!player.getAbilities().instabuild && player.getFoodData().getFoodLevel() == 0) return InteractionResult.FAIL;
                int speed = Math.min(12, state.getValue(LEVEL) + 1);
                level.setBlock(pos, state.setValue(LEVEL, speed), Block.UPDATE_ALL);
                server.scheduleTick(pos, this, 20);
                PowerGrid.activate(server, pos);
                player.causeFoodExhaustion(0.06f);
                player.displayClientMessage(Component.translatable("real_electric.crank", speed * 2),true);
            }
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }

    @Override protected void tick(BlockState state, ServerLevel level, BlockPos pos, RandomSource random) {
        if (kind != Kind.GENERATOR) return;
        int speed = state.getValue(LEVEL);
        if (speed == 0) return;
        level.setBlock(pos, state.setValue(LEVEL, speed - 1), Block.UPDATE_ALL);
        PowerGrid.activate(level, pos);
        if (speed > 1) level.scheduleTick(pos,this,20);
    }
}
