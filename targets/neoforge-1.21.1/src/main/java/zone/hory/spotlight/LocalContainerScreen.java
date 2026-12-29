package zone.hory.spotlight;

import zone.hory.spotlight.ui.ClientChestMenu;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;


public abstract class LocalContainerScreen extends AbstractContainerScreen<ClientChestMenu> {
    protected LocalContainerScreen(ClientChestMenu menu, Component title) {
        super(menu, menu.getActor().getInventory(), title);
        imageWidth = 176;
        imageHeight = 222;
    }

    @Override
    protected final void slotClicked(Slot slot, int slotId, int button, ClickType input) {
        localSlotClicked(slot == null ? slotId : slot.index, button, input);
    }

    protected abstract void localSlotClicked(int slotId, int button, ClickType input);
}
