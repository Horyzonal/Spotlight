package zone.hory.spotlight.mixin;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import zone.hory.spotlight.LocalContainerScreen;

@Mixin(AbstractContainerScreen.class)
public abstract class LocalContainerLifecycleMixin {
    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/player/LocalPlayer;closeContainer()V"))
    private void spotlight$closeLocalMenu(LocalPlayer player) {
        if ((Object) this instanceof LocalContainerScreen) {
            ((LocalContainerScreen) (Object) this).onClose();
        } else {
            player.closeContainer();
        }
    }
}
