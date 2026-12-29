package zone.hory.spotlight;

import zone.hory.spotlight.ui.ClientChestMenu;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.ContainerInput;

/** Vanilla passes null for outside clicks despite its non-null package annotations. */
public abstract class LocalContainerScreen extends AbstractContainerScreen<ClientChestMenu> {
    private static final VarHandle LOCAL_QUICK_CRAFTING;

    static {
        try {
            LOCAL_QUICK_CRAFTING = MethodHandles.privateLookupIn(AbstractContainerScreen.class, MethodHandles.lookup())
                .findVarHandle(AbstractContainerScreen.class, "isQuickCrafting", boolean.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    protected final void resetLocalQuickCrafting() {
        LOCAL_QUICK_CRAFTING.set(this, false);
        quickCraftSlots.clear();
    }

    protected LocalContainerScreen(ClientChestMenu menu, Component title) {
        super(menu, menu.getActor().getInventory(), title, 176, 222);
    }

    @Override
    protected final void slotClicked(SlotWidget slot, int slotId, int button, ContainerInput input) {
        localSlotClicked(slot == null ? slotId : slot.slot().index, button, input);
    }

    protected abstract void localSlotClicked(int slotId, int button, ContainerInput input);
}
