package zone.hory.spotlight.ui;

import java.lang.reflect.Field;
import net.minecraft.client.Minecraft;
import sun.misc.Unsafe;

/** Provides client state without starting a window or game. */
public final class HeadlessInputClient implements AutoCloseable {
    private final Field instance;
    private final Object previous;

    public HeadlessInputClient() throws ReflectiveOperationException {
        instance = Minecraft.class.getDeclaredField("instance");
        instance.setAccessible(true);
        previous = instance.get(null);
        Field access = Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        instance.set(null, ((Unsafe) access.get(null)).allocateInstance(ContextHeadlessState.TestClient.class));
    }

    @Override public void close() throws IllegalAccessException { instance.set(null, previous); }
}
