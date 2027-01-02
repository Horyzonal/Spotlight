package zone.hory.spotlight.platform;

import java.lang.reflect.Field;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import com.mojang.blaze3d.font.GlyphInfo;
import com.mojang.blaze3d.platform.TextInputManager;
import com.mojang.text2speech.Narrator;
import net.minecraft.client.GameNarrator;
import net.minecraft.client.InputType;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GlyphSource;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.gui.font.glyphs.EffectGlyph;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.util.RandomSource;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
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

    // Headless fixtures do not run the player tick that synchronizes main-hand equipment.
    private static final class HeldItemPlayer extends LocalPlayer {
        private HeldItemPlayer() { super(null, null, null, null, null, null, false, null, null); }
        @Override public net.minecraft.world.item.ItemStack getItemBySlot(net.minecraft.world.entity.EquipmentSlot slot) {
            return slot == net.minecraft.world.entity.EquipmentSlot.MAINHAND
                ? getInventory().getSelectedItem() : super.getItemBySlot(slot);
        }
    }

    private static final class SilentSoundManager extends net.minecraft.client.sounds.SoundManager {
        private SilentSoundManager() { super(null); }
        @Override public net.minecraft.client.sounds.SoundEngine.PlayResult play(net.minecraft.client.resources.sounds.SoundInstance sound) { return net.minecraft.client.sounds.SoundEngine.PlayResult.NOT_STARTED; }
    }

    public InventoryIndexClient() throws ReflectiveOperationException {
        Field access = Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        unsafe = (Unsafe) access.get(null);
        instance = Minecraft.class.getDeclaredField("instance");
        instance.setAccessible(true);
        previous = instance.get(null);
        client = (Minecraft) unsafe.allocateInstance(Minecraft.class);
        put(client, "soundManager", unsafe.allocateInstance(SilentSoundManager.class));
        player = (LocalPlayer) unsafe.allocateInstance(HeldItemPlayer.class);
        level = (ClientLevel) unsafe.allocateInstance(ClientLevel.class);
        connection = (ClientPacketListener) unsafe.allocateInstance(ClientPacketListener.class);

        RegistryAccess.Frozen registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        put(connection, "registryAccess", registries);
        // serverData belongs to ClientCommonPacketListenerImpl, not ClientPacketListener.
        put(connection, "serverData", new ServerData("inventory-index-test", "example.invalid", ServerData.Type.OTHER));
        put(connection, "minecraft", client);
        put(level, "dimension", Level.OVERWORLD);
        put(level, "registryAccess", registries);
        put(level, "connection", connection);
        put(level, "minecraft", client);
        put(player, "connection", connection);
        put(player, "minecraft", client);
        Field entityLevel = Entity.class.getDeclaredField("level");
        unsafe.putObject(player, unsafe.objectFieldOffset(entityLevel), level);
        Inventory inventory = new Inventory(player, new EntityEquipment());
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
        put(client, "textInputManager", new TextInputManager(null) {
            @Override public void onTextInputFocusChange(Object owner, boolean focused) {}
            @Override public void setTextInputArea(int x, int y, int width, int height) {}
        });
        GameNarrator narrator = (GameNarrator) unsafe.allocateInstance(GameNarrator.class);
        put(narrator, "minecraft", client);
        put(narrator, "narrator", Narrator.EMPTY);
        put(client, "narrator", narrator);
        BakedGlyph glyph = new BakedGlyph() {
            @Override public GlyphInfo info() { return GlyphInfo.simple(6f); }
            @Override public TextRenderable.Styled createGlyph(float x, float y, int color, int shadowColor,
                    Style style, float boldOffset, float shadowOffset) {
                throw new AssertionError("Unexpected rendering");
            }
        };
        GlyphSource source = new GlyphSource() {
            @Override public BakedGlyph getGlyph(int codePoint) { return glyph; }
            @Override public BakedGlyph getRandomGlyph(RandomSource random, int width) { return glyph; }
        };
        put(client, "font", new Font(new Font.Provider() {
            @Override public GlyphSource glyphs(FontDescription description) { return source; }
            @Override public EffectGlyph effect() { throw new AssertionError("Unexpected glyph access"); }
        }));
        instance.set(null, client);
    }

    private void put(Object target, String name, Object value) throws ReflectiveOperationException {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                unsafe.putObject(target, unsafe.objectFieldOffset(field), value);
                return;
            } catch (NoSuchFieldException ignored) {}
        }
        throw new NoSuchFieldException(target.getClass().getName() + "." + name);
    }

    public void initScreen(Screen screen, int width, int height) throws ReflectiveOperationException {
        put(client.gui, "screen", screen);
        screen.init(width, height);
    }

    /** Deliver worker callbacks on the fixture's game thread without starting a game loop. */
    public void runTasks() {
        if (Thread.currentThread() != client.getRunningThread()) throw new IllegalStateException("Not the game thread");
        for (Runnable task; (task = tasks.poll()) != null;) task.run();
    }

    public ContainerScreen openChest() throws ReflectiveOperationException {
        ChestMenu menu = new ChestMenu(MenuType.GENERIC_9x3, 1, player.getInventory(), new SimpleContainer(27), 3);
        ContainerScreen screen = new ContainerScreen(menu, player.getInventory(), Component.literal("Integration chest"));
        put(screen, "minecraft", client);
        player.containerMenu = menu;
        put(client.gui, "screen", screen);
        return screen;
    }

    public void changeDimension(boolean nether) throws ReflectiveOperationException {
        put(level, "dimension", nether ? Level.NETHER : Level.OVERWORLD);
    }

    public void closeChest() throws ReflectiveOperationException {
        player.containerMenu = player.inventoryMenu;
        put(client.gui, "screen", null);
    }

    @Override
    public void close() throws IllegalAccessException {
        instance.set(null, previous);
    }
}
