package zone.hory.spotlight.mixin;

import java.lang.reflect.Method;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Calls injection bodies, not transformed vanilla dispatch. */
public final class ContextInputProbe {
    private final RegionSelectionAttackMixin attack = new RegionSelectionAttackMixin() {};
    private final RegionSelectionMouseMixin mouse = new RegionSelectionMouseMixin() {};

    private static void invoke(Object target, Class<?> owner, String name, Class<?>[] types, Object... args) throws Exception {
        Method method = owner.getDeclaredMethod(name, types);
        method.setAccessible(true);
        method.invoke(target, args);
    }

    public boolean mouse(long window, int button, int action) throws Exception {
        CallbackInfo callback = new CallbackInfo("onButton", true);
        invoke(mouse, RegionSelectionMouseMixin.class, "spotlight$select",
            new Class<?>[]{long.class, MouseButtonInfo.class, int.class, CallbackInfo.class},
            window, new MouseButtonInfo(button, 0), action, callback);
        return callback.isCancelled();
    }

    public boolean attack() throws Exception {
        CallbackInfoReturnable<Boolean> callback = new CallbackInfoReturnable<>("startAttack", true);
        invoke(attack, RegionSelectionAttackMixin.class, "spotlight$blockAttack",
            new Class<?>[]{CallbackInfoReturnable.class}, callback);
        if (callback.isCancelled() && callback.getReturnValueZ()) throw new AssertionError("Attack allowed");
        return callback.isCancelled();
    }

    public boolean use() throws Exception {
        CallbackInfo callback = new CallbackInfo("startUseItem", true);
        invoke(attack, RegionSelectionAttackMixin.class, "spotlight$blockUse", new Class<?>[]{CallbackInfo.class}, callback);
        return callback.isCancelled();
    }

    public boolean heldAttack() throws Exception {
        CallbackInfo callback = new CallbackInfo("continueAttack", true);
        invoke(attack, RegionSelectionAttackMixin.class, "spotlight$blockHeldAttack",
            new Class<?>[]{boolean.class, CallbackInfo.class}, true, callback);
        return callback.isCancelled();
    }
}
