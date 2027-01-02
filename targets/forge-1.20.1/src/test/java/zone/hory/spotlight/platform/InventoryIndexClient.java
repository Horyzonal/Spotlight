package zone.hory.spotlight.platform;

import java.lang.reflect.Field;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import com.mojang.blaze3d.font.GlyphInfo;
import com.mojang.text2speech.Narrator;
import net.minecraft.client.GameNarrator;
import net.minecraft.client.InputType;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.RandomSource;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.level.Level;
import sun.misc.Unsafe;

/** Native inventory/menu objects; no window, network connection, or Minecraft constructor. */
public final class InventoryIndexClient implements AutoCloseable {
    public final Minecraft client;
    public final LocalPlayer player;
    public final ClientLevel level;
    public final ClientPacketListener connection;
    private final Field instance;
    private final Object previous;
    private final Unsafe unsafe;
    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();

    private static final class SilentSoundManager extends net.minecraft.client.sounds.SoundManager {
        private SilentSoundManager() { super(null); }
        @Override public void play(net.minecraft.client.resources.sounds.SoundInstance sound) {}
    }

    public InventoryIndexClient() throws ReflectiveOperationException { this(Minecraft.class); }

    public InventoryIndexClient(Class<? extends Minecraft> clientType) throws ReflectiveOperationException {
        Field access = Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        unsafe = (Unsafe) access.get(null);
        instance = Minecraft.class.getDeclaredField("instance");
        instance.setAccessible(true);
        previous = instance.get(null);
        client = (Minecraft) unsafe.allocateInstance(clientType);
        put(client, "soundManager", unsafe.allocateInstance(SilentSoundManager.class));
        player = (LocalPlayer) unsafe.allocateInstance(LocalPlayer.class);
        level = (ClientLevel) unsafe.allocateInstance(ClientLevel.class);
        connection = (ClientPacketListener) unsafe.allocateInstance(ClientPacketListener.class);

        RegistryAccess.Frozen registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        put(connection, "registryAccess", net.minecraft.client.multiplayer.ClientRegistryLayer.createRegistryAccess());
        // serverData belongs to ClientCommonPacketListenerImpl, not ClientPacketListener.
        put(connection, "serverData", new ServerData("inventory-index-test", "example.invalid", false));
        put(connection, "minecraft", client);
        put(level, "dimension", Level.OVERWORLD);
        put(level, "registryAccess", registries);
        put(level, "connection", connection);
        put(level, "minecraft", client);
        put(player, "connection", connection);
        put(player, "minecraft", client);
        Field entityLevel = Entity.class.getDeclaredField("level");
        unsafe.putObject(player, unsafe.objectFieldOffset(entityLevel), level);
        Inventory inventory = new Inventory(player);
        Field playerInventory = Player.class.getDeclaredField("inventory");
        unsafe.putObject(player, unsafe.objectFieldOffset(playerInventory), inventory);
        InventoryMenu menu = new InventoryMenu(inventory, true, player);
        put(player, "inventoryMenu", menu);
        player.containerMenu = menu;
        client.player = player;
        client.level = level;
        put(client, "gui", unsafe.allocateInstance(Gui.class));
        put(client, "gameThread", Thread.currentThread());
        put(client, "pendingRunnables", tasks);
        put(client, "lastInputType", InputType.MOUSE);
        put(client, "keyboardHandler", new KeyboardHandler(client));
        GameNarrator narrator = (GameNarrator) unsafe.allocateInstance(GameNarrator.class);
        put(narrator, "minecraft", client);
        put(narrator, "narrator", Narrator.EMPTY);
        put(client, "narrator", narrator);
        com.mojang.blaze3d.font.GlyphInfo glyph = new com.mojang.blaze3d.font.GlyphInfo() {
            @Override public float getAdvance() { return 6f; }
            @Override public BakedGlyph bake(java.util.function.Function<com.mojang.blaze3d.font.SheetGlyphInfo, BakedGlyph> baker) {
                throw new AssertionError("Unexpected rendering");
            }
        };
        net.minecraft.client.gui.font.FontSet fonts = new net.minecraft.client.gui.font.FontSet(null, new net.minecraft.resources.ResourceLocation("minecraft", "default")) {
            @Override public com.mojang.blaze3d.font.GlyphInfo getGlyphInfo(int codePoint, boolean filter) { return glyph; }
        };
        put(client, "font", new Font(id -> fonts, false));
        instance.set(null, client);
    }

    private void put(Object target, String name, Object value) throws ReflectiveOperationException {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                if (value != null && !field.getType().isInstance(value)) throw new IllegalArgumentException(name + ": expected " + field.getType() + ", got " + value.getClass());
                unsafe.putObject(target, unsafe.objectFieldOffset(field), value);
                return;
            } catch (NoSuchFieldException ignored) {}
        }
        throw new NoSuchFieldException(target.getClass().getName() + "." + name);
    }

    public void initScreen(Screen screen, int width, int height) throws ReflectiveOperationException {
        client.screen = screen;
        screen.init(client, width, height);
    }

    /** Deliver worker callbacks on the fixture's game thread without starting a game loop. */
    public void runTasks() {
        if (!client.isSameThread()) throw new IllegalStateException("Not the game thread");
        for (Runnable task; (task = tasks.poll()) != null;) task.run();
    }

    public ContainerScreen openChest() throws ReflectiveOperationException {
        ChestMenu menu = new ChestMenu(MenuType.GENERIC_9x3, 1, player.getInventory(), new SimpleContainer(27), 3);
        ContainerScreen screen = new ContainerScreen(menu, player.getInventory(), Component.literal("Integration chest"));
        put(screen, "minecraft", client);
        player.containerMenu = menu;
        client.screen = screen;
        return screen;
    }

    public void changeDimension(boolean nether) throws ReflectiveOperationException {
        put(level, "dimension", nether ? Level.NETHER : Level.OVERWORLD);
    }

    public void closeChest() throws ReflectiveOperationException {
        player.containerMenu = player.inventoryMenu;
        client.screen = null;
    }

    @Override
    public void close() throws IllegalAccessException {
        instance.set(null, previous);
    }
}
