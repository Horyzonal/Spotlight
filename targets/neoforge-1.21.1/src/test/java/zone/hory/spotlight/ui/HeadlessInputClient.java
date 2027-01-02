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
        Minecraft client = (Minecraft) ((Unsafe) access.get(null)).allocateInstance(ContextHeadlessState.TestClient.class);
        Field input = Minecraft.class.getDeclaredField("lastInputType");
        input.setAccessible(true);
        input.set(client, net.minecraft.client.InputType.MOUSE);
        instance.set(null, client);
    }

    @Override public void close() throws IllegalAccessException { instance.set(null, previous); }
}
