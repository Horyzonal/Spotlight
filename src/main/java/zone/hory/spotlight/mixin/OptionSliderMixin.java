package zone.hory.spotlight.mixin;

import zone.hory.spotlight.platform.ExtendedOptions;
import net.minecraft.client.OptionInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(targets = "net.minecraft.client.OptionInstance$OptionInstanceSliderButton")
abstract class OptionSliderMixin {
    @Redirect(method = "<init>(Lnet/minecraft/client/Options;IIIILnet/minecraft/client/OptionInstance;Lnet/minecraft/client/OptionInstance$SliderableValueSet;Lnet/minecraft/client/OptionInstance$TooltipSupplier;Lnet/minecraft/client/OptionInstance$ValueUpdateListener;Z)V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;"), require = 1, allow = 1)
    private static Object spotlight$initialValue(OptionInstance<?> option) {
        return ExtendedOptions.vanillaValue(option);
    }

    @Redirect(method = "resetValue()V", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;"), require = 2, allow = 2)
    private Object spotlight$resetValue(OptionInstance<?> option) {
        return ExtendedOptions.vanillaValue(option);
    }
}
