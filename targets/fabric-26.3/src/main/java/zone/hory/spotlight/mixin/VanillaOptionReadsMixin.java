package zone.hory.spotlight.mixin;

import zone.hory.spotlight.platform.ExtendedOptions;
import net.minecraft.client.OptionInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;


@Mixin(targets = "net.minecraft.client.Options$3")
public abstract class VanillaOptionReadsMixin {
    public static volatile boolean applied = false;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void spotlight$markApplied(CallbackInfo ci) {
        applied = true;
    }

    @Redirect(method = "process(Ljava/lang/String;Lnet/minecraft/client/OptionInstance;)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;"), require = 1, allow = 1)
    private Object spotlight$vanillaValue(OptionInstance<?> option) {
        return ExtendedOptions.vanillaValue(option);
    }
}
