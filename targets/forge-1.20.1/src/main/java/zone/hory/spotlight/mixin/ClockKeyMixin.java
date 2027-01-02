package zone.hory.spotlight.mixin;

import net.minecraft.client.KeyboardHandler;
import zone.hory.spotlight.ui.KeyEvent;
import zone.hory.spotlight.platform.ClockTools;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardHandler.class)
abstract class ClockKeyMixin {
    @Inject(method = "keyPress(JIIII)V", at = @At("HEAD"), cancellable = true)
    private void spotlight$clock(long window, int key, int scancode, int action, int modifiers, CallbackInfo ci) {
        if (window == net.minecraft.client.Minecraft.getInstance().getWindow().getWindow()
                && (zone.hory.spotlight.platform.ContextTools.INSTANCE.keySelect(key, action)
                    || ClockTools.key(new KeyEvent(key, scancode, modifiers), action))) ci.cancel();
    }
}
