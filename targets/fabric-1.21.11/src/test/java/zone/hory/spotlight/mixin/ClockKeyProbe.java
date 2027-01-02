package zone.hory.spotlight.mixin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Invoke the real injection body without a mixin agent or a live keyboard/window. */
public final class ClockKeyProbe extends ClockKeyMixin {
    public boolean route(long window, int action, KeyEvent event) throws ReflectiveOperationException {
        Method method = ClockKeyMixin.class.getDeclaredMethod("spotlight$clock", long.class, int.class, KeyEvent.class, CallbackInfo.class);
        method.setAccessible(true);
        CallbackInfo callback = new CallbackInfo("keyPress", true);
        try {
            method.invoke(this, window, action, event, callback);
        } catch (InvocationTargetException failure) {
            throw new AssertionError("ClockKeyMixin callback failed", failure.getCause());
        }
        return callback.isCancelled();
    }
}
