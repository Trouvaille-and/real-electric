package dev.real.electric;

import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.minecraft.server.level.ServerLevel;

@Mod(RealElectric.ID)
public final class RealElectric {
    public static final String ID = "real_electric";
    private static volatile boolean managed;
    public static void setManaged(boolean enabled) { managed = enabled; }
    public static void tickManaged(ServerLevel level) { PowerGrid.tick(level); }
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(ID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(ID);

    public RealElectric(IEventBus bus) {
        for (var kind : GridBlock.Kind.values()) {
            var properties = BlockBehaviour.Properties.of()
                    .strength(kind.wire() ? 0.4f : 2f).noOcclusion()
                    .lightLevel(state -> kind == GridBlock.Kind.LAMP ? state.getValue(GridBlock.LEVEL) : 0);
            if (kind.wire()) properties.noCollission();
            var block = BLOCKS.register(kind.id, () -> new GridBlock(kind, properties));
            ITEMS.registerSimpleBlockItem(kind.id, block);
        }
        ITEMS.registerItem("voltmeter", Meter::new, new Item.Properties().stacksTo(1));
        ITEMS.registerSimpleItem("burnt_wire");
        BLOCKS.register(bus);
        ITEMS.register(bus);
        bus.addListener((BuildCreativeModeTabContentsEvent event) -> {
            if (event.getTabKey() == CreativeModeTabs.REDSTONE_BLOCKS) ITEMS.getEntries().forEach(item -> event.accept(item.get()));
        });
        NeoForge.EVENT_BUS.addListener((LevelTickEvent.Post event) -> {
            if (!managed && event.getLevel() instanceof ServerLevel level && level.getGameTime() % 5 == 0) tickManaged(level);
        });
    }

    static Item burntWire() {
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.get(
                net.minecraft.resources.ResourceLocation.fromNamespaceAndPath(ID, "burnt_wire"));
    }
}
