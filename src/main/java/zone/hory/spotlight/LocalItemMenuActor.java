package zone.hory.spotlight;

import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.RemotePlayer;

/** Detached: never registered with the level or assigned to Minecraft.player. */
public final class LocalItemMenuActor {
    private LocalItemMenuActor() {}

    public static RemotePlayer create() {
        Minecraft client = Minecraft.getInstance();
        return new RemotePlayer(Objects.requireNonNull(client.level, "No client level"),
            Objects.requireNonNull(client.player, "No client player").getGameProfile());
    }
}
