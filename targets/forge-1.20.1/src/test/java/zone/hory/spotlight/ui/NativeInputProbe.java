package zone.hory.spotlight.ui;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;

/** Raw injection bodies; Minecraft dependencies still come from the native loader. */
public final class NativeInputProbe {
    private final ClassLoader raw = new ClassLoader(NativeInputProbe.class.getClassLoader()) {
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("zone.hory.spotlight.mixin.")) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> type = findLoadedClass(name);
                if (type == null) {
                    try (var bytes = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                        if (bytes == null) throw new ClassNotFoundException(name);
                        byte[] code = bytes.readAllBytes();
                        type = defineClass(name, code, 0, code.length);
                    } catch (IOException failure) { throw new ClassNotFoundException(name, failure); }
                }
                if (resolve) resolveClass(type);
                return type;
            }
        }
    };
    private final Object clock;
    private final Object context;
    public NativeInputProbe() throws ReflectiveOperationException {
        clock = raw.loadClass("zone.hory.spotlight.mixin.ClockKeyProbe").getConstructor().newInstance();
        context = raw.loadClass("zone.hory.spotlight.mixin.ContextInputProbe").getConstructor().newInstance();
    }
    private boolean call(Object target, String name, Class<?>[] types, Object... args) throws ReflectiveOperationException {
        try { return (boolean) target.getClass().getMethod(name, types).invoke(target, args); }
        catch (InvocationTargetException failure) { throw new AssertionError("Native input callback failed", failure.getCause()); }
    }
    public boolean route(long window, int key, int scancode, int action, int modifiers) throws ReflectiveOperationException {
        return call(clock, "route", new Class<?>[]{long.class, int.class, int.class, int.class, int.class}, window, key, scancode, action, modifiers);
    }
    public boolean mouse(long window, int button, int action) throws ReflectiveOperationException {
        return call(context, "mouse", new Class<?>[]{long.class, int.class, int.class}, window, button, action);
    }
    public boolean attack() throws ReflectiveOperationException { return call(context, "attack", new Class<?>[0]); }
    public boolean use() throws ReflectiveOperationException { return call(context, "use", new Class<?>[0]); }
    public boolean heldAttack() throws ReflectiveOperationException { return call(context, "heldAttack", new Class<?>[0]); }
}
