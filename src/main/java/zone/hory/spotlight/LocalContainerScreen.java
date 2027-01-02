package zone.hory.spotlight;

import zone.hory.spotlight.ui.ClientChestMenu;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.ContainerInput;

/** Vanilla passes null for outside clicks despite its non-null package annotations. */
public abstract class LocalContainerScreen extends AbstractContainerScreen<ClientChestMenu> {

    protected LocalContainerScreen(ClientChestMenu menu, Component title) {
        super(menu, menu.getActor().getInventory(), title, 176, menu.getImageHeight());
        inventoryLabelY = menu.getRows() * 18 + 19;
    }

    @Override
    protected final void slotClicked(SlotWidget slot, int slotId, int button, ContainerInput input) {
        localSlotClicked(slot == null ? slotId : slot.slot().index, button, input);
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

    @Override
    protected final void updateSlotWidgets() {
        List<SlotWidget> widgets = new ArrayList<>();
        for (var slot : menu.slots) {
            widgets.add(new SlotWidget(slot, minecraft, imageWidth, leftPos, topPos, SlotWidget.defaultTooltip(minecraft)) {
                @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) { return false; }
                @Override public void clickSlot(ContainerInput input) {}
                @Override public void onStopHovering() {}
            });
        }
        setSlotWidgets(widgets);
    }

    protected abstract void localSlotClicked(int slotId, int button, ContainerInput input);
}
