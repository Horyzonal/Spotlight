package zone.hory.spotlight.mixin;

import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.input.KeyEvent;
import zone.hory.spotlight.platform.ClockTools;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardHandler.class)
abstract class ClockKeyMixin {
    @Inject(method = "keyPress(JILnet/minecraft/client/input/KeyEvent;)V", at = @At("HEAD"), cancellable = true)
    private void spotlight$clock(long window, int action, KeyEvent event, CallbackInfo ci) {
        if (window == net.minecraft.client.Minecraft.getInstance().getWindow().handle()
                && (zone.hory.spotlight.platform.ContextTools.INSTANCE.keySelect(event.key(), action)
                    || ClockTools.key(event, action))) ci.cancel();
    }
}
