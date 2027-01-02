package zone.hory.spotlight.mixin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Invoke the real injection body without a mixin agent or a live keyboard/window. */
public final class ClockKeyProbe extends ClockKeyMixin {
    public boolean route(long window, int key, int scancode, int action, int modifiers) throws ReflectiveOperationException {
        Method method = ClockKeyMixin.class.getDeclaredMethod("spotlight$clock", long.class, int.class, int.class, int.class, int.class, CallbackInfo.class);
        method.setAccessible(true);
        CallbackInfo callback = new CallbackInfo("keyPress", true);
        try {
            method.invoke(this, window, key, scancode, action, modifiers, callback);
        } catch (InvocationTargetException failure) {
            throw new AssertionError("ClockKeyMixin callback failed", failure.getCause());
        }
        return callback.isCancelled();
    }
}
