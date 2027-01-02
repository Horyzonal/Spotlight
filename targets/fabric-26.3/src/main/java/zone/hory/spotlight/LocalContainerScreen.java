package zone.hory.spotlight;

import zone.hory.spotlight.ui.ClientChestMenu;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;

/** Vanilla passes null for outside clicks despite its non-null package annotations. */
public abstract class LocalContainerScreen extends AbstractContainerScreen<ClientChestMenu> {
    protected LocalContainerScreen(ClientChestMenu menu, Component title) {
        super(menu, menu.getActor().getInventory(), title, 176, menu.getImageHeight());
        inventoryLabelY = menu.getRows() * 18 + 19;
    }

    @Override
    protected final void slotClicked(Slot slot, int slotId, int button, ContainerInput input) {
        localSlotClicked(slot == null ? slotId : slot.index, button, input);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(null);
    }

    @Override
    public void removed() {
        menu.removed(menu.getActor());
    }

    @Override
    protected final void handleSlotStateChanged(int slotId, int containerId, boolean state) {}

    // Bundle selection handlers send packets independently of slotClicked.
    @Override
    protected final void addItemSlotMouseAction(net.minecraft.client.gui.ItemSlotMouseAction action) {}

    protected abstract void localSlotClicked(int slotId, int button, ContainerInput input);
}
