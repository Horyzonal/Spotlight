package zone.hory.spotlight.mixin;

import zone.hory.spotlight.ui.SpotlightScreen;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Gui.class)
public abstract class SpotlightInputMixin {
    @Unique private LocalPlayer spotlight$player;
    @Unique private ClientLevel spotlight$level;
    @Unique private boolean spotlight$sprinting;
    @Unique private boolean spotlight$returning;
    @Unique private int spotlight$screenDepth;

    @Inject(method = "setScreen(Lnet/minecraft/client/gui/screens/Screen;)V", at = @At("HEAD"))
    private void spotlight$captureInput(Screen next, CallbackInfo ci) {
        // grabMouse re-enters setScreen(null) while closing. Only the outer
        // transition owns the captured movement/sprint state.
        if (++spotlight$screenDepth != 1) return;
        Minecraft client = Minecraft.getInstance();
        Screen current = client.gui.screen();
        if (current == null && next instanceof SpotlightScreen) {
            spotlight$player = client.player;
            spotlight$level = client.level;
            spotlight$sprinting = client.player != null && client.player.isSprinting();
        }
        boolean ownScreen = current != null && current.getClass().getName().startsWith("zone.hory.spotlight.ui.");
        spotlight$returning = ownScreen && next == null && spotlight$player != null;
        if (next != null && !next.getClass().getName().startsWith("zone.hory.spotlight.ui.")) {
            spotlight$player = null;
            spotlight$level = null;
            spotlight$sprinting = false;
        }
    }

    @Inject(method = "setScreen(Lnet/minecraft/client/gui/screens/Screen;)V", at = @At("RETURN"))
    private void spotlight$restoreInput(Screen next, CallbackInfo ci) {
        if (--spotlight$screenDepth != 0) return;
        if (!spotlight$returning) return;
        spotlight$returning = false;
        Minecraft client = Minecraft.getInstance();
        if (client.gui.screen() == null && client.isWindowActive()
                && client.player == spotlight$player && client.level == spotlight$level) {
            // Poll physical keys, not the stale key states released when the menu opened.
            KeyMapping.setAll();
            if (spotlight$sprinting && client.options.keyUp.isDown()) {
                client.player.setSprinting(true);
            }
        }
        spotlight$player = null;
        spotlight$level = null;
        spotlight$sprinting = false;
    }
}
