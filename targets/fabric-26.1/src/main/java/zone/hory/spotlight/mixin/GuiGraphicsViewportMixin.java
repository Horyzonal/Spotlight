package zone.hory.spotlight.mixin;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import zone.hory.spotlight.GuiGraphicsAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GuiGraphicsExtractor.class)
abstract class GuiGraphicsViewportMixin implements GuiGraphicsAccessor {
    @Shadow @Final @Mutable private int mouseX;
    @Shadow @Final @Mutable private int mouseY;
    @Unique private float spotlight$scale;
    @Unique private int spotlight$width;
    @Unique private int spotlight$height;

    @Override public int spotlight$mouseX() { return mouseX; }
    @Override public int spotlight$mouseY() { return mouseY; }
    @Override public void spotlight$mouseX(int x) { mouseX = x; }
    @Override public void spotlight$mouseY(int y) { mouseY = y; }

    @Override public void spotlight$viewport(float scale, int width, int height) {
        spotlight$scale = scale;
        spotlight$width = width;
        spotlight$height = height;
    }

    @Inject(method = "guiWidth", at = @At("HEAD"), cancellable = true)
    private void spotlight$guiWidth(CallbackInfoReturnable<Integer> result) {
        if (spotlight$scale > 0) result.setReturnValue(spotlight$width);
    }

    @Inject(method = "guiHeight", at = @At("HEAD"), cancellable = true)
    private void spotlight$guiHeight(CallbackInfoReturnable<Integer> result) {
        if (spotlight$scale > 0) result.setReturnValue(spotlight$height);
    }

    @Inject(method = "containsPointInScissor", at = @At("HEAD"), cancellable = true)
    private void spotlight$scissor(int x, int y, CallbackInfoReturnable<Boolean> result) {
        if (spotlight$scale > 0) {
            float scale = spotlight$scale;
            spotlight$scale = 0;
            try {
                result.setReturnValue(((GuiGraphicsExtractor) (Object) this).containsPointInScissor(
                    Math.round(x * scale), Math.round(y * scale)));
            } finally {
                spotlight$scale = scale;
            }
        }
    }
}
