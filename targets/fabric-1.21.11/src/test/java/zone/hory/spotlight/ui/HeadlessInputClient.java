package zone.hory.spotlight.ui;

import java.lang.reflect.Field;
import net.minecraft.client.InputType;
import net.minecraft.client.Minecraft;
import sun.misc.Unsafe;

/** Only input state is needed by native widget hit testing; no window or game startup. */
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
        input.set(client, InputType.MOUSE);
        Field gui = Minecraft.class.getDeclaredField("gui");
        gui.setAccessible(true);
        gui.set(client, ((Unsafe) access.get(null)).allocateInstance(net.minecraft.client.gui.Gui.class));
        instance.set(null, client);
    }

    @Override
    public void close() throws IllegalAccessException {
        instance.set(null, previous);
    }
}
