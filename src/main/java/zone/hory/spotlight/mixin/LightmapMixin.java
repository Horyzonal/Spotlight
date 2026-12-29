package zone.hory.spotlight.mixin;

import zone.hory.spotlight.platform.ExtendedOptions;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Slice;

@Mixin(LightmapRenderStateExtractor.class)
abstract class LightmapMixin {
    @Redirect(method = "extract(Lnet/minecraft/client/renderer/state/LightmapRenderState;F)V", slice = @Slice(from = @At(value = "INVOKE", target = "Lnet/minecraft/client/Options;gamma()Lnet/minecraft/client/OptionInstance;")),
        at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(FF)F", ordinal = 0), require = 1, allow = 1)
    private float spotlight$gamma(float minimum, float brightness) {
        return ExtendedOptions.gammaActive() ? brightness : Math.max(minimum, brightness);
    }
}
