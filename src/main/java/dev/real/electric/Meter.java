package dev.real.electric;

import java.util.Locale;
import dev.real.electric.api.ElectricApi;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.context.UseOnContext;

final class Meter extends Item {
    Meter(Properties properties) { super(properties); }
    @Override public InteractionResult useOn(UseOnContext context) {
        if (!context.getLevel().isClientSide && context.getPlayer() != null) {
            var level = context.getLevel();
            var pos = context.getClickedPos();
            context.getPlayer().displayClientMessage(Component.translatable("real_electric.reading",
                    fmt(ElectricApi.voltage(level, pos)), fmt(ElectricApi.current(level, pos)),
                    fmt(ElectricApi.powerW(level, pos))), true);
        }
        return InteractionResult.sidedSuccess(context.getLevel().isClientSide);
    }
    private static String fmt(double value) { return String.format(Locale.ROOT, "%.3f", value); }
}
