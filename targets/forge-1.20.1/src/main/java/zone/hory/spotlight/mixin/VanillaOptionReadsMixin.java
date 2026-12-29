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
    // Mixin 0.8.5 forbids non-private static fields; the flag lives in ExtendedOptions instead.
    @Inject(method = "<init>", at = @At("RETURN"))
    private void spotlight$markApplied(CallbackInfo ci) {
        ExtendedOptions.markVanillaReadsApplied();
    }

    @Redirect(method = "process(Ljava/lang/String;Lnet/minecraft/client/OptionInstance;)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;"))
    private Object spotlight$vanillaValue(OptionInstance<?> option) {
        return ExtendedOptions.vanillaValue(option);
    }
}
