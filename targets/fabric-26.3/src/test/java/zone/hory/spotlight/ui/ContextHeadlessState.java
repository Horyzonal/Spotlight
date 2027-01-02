package zone.hory.spotlight.ui;

import java.lang.reflect.Field;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import sun.misc.Unsafe;

/** Adds deterministic world/input state to the existing InventoryIndexClient fixture. */
public final class ContextHeadlessState {
    private static final Unsafe UNSAFE;
    static {
        try {
            Field field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            UNSAFE = (Unsafe) field.get(null);
        } catch (Exception failure) { throw new ExceptionInInitializerError(failure); }
    }
    public static void put(Object target, String name, Object value) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {}
        }
        throw new NoSuchFieldException(name);
    }
    public static void linkEquipment(LocalPlayer player) throws Exception {
        Field field = player.getInventory().getClass().getDeclaredField("equipment");
        field.setAccessible(true);
        put(player, "equipment", field.get(player.getInventory()));
    }
    public static <T> T allocate(Class<T> type) throws Exception { return type.cast(UNSAFE.allocateInstance(type)); }

    public static void install(Minecraft client) throws Exception {
        Window window = allocate(Window.class);
        put(window, "handle", 42L);
        put(window, "focused", true);
        put(client, "window", window);
        MouseHandler mouse = allocate(MouseHandler.class);
        put(mouse, "mouseGrabbed", true);
        put(client, "mouseHandler", mouse);
        TestGui gui = allocate(TestGui.class);
        gui.client = client;
        put(client, "gui", gui);
        TestLevel level = allocate(TestLevel.class);
        level.loaded = true;
        put(level, "connection", client.player.connection);
        TestPlayer player = allocate(TestPlayer.class);
        put(player, "level", level);
        put(player, "connection", client.player.connection);
        client.level = level;
        client.player = player;
    }

    // No vanilla screen lifecycle: it requires renderer/window services absent from this fixture.
    public static class TestGui extends Gui {
        Minecraft client;
        private Screen current;
        private TestGui() { super(null, null, null); }
        @Override public Screen screen() { return current; }
        @Override public void setScreen(Screen screen) {
            current = screen;
            if (screen != null) screen.init(800, 480);
        }
    }
    public static class TestLevel extends ClientLevel {
        public boolean loaded;
        private TestLevel() { super(null, null, null, null, 0, 0, null, false, 0L, 0); }
        @Override public boolean hasChunkAt(BlockPos pos) { return loaded; }
    }
    public static class TestPlayer extends LocalPlayer {
        public boolean dead;
        public int stops;
        private TestPlayer() { super(null, null, null, null, null, null, false, null, null); }
        @Override public boolean isDeadOrDying() { return dead; }
        @Override public void stopUsingItem() { stops++; }
    }
}
