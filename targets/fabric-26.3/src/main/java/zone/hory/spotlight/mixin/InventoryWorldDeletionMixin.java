package zone.hory.spotlight.mixin;

import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import zone.hory.spotlight.platform.InventoryWorldIdentityKt;

import java.nio.file.Path;

@Mixin(LevelStorageSource.LevelStorageAccess.class)
public abstract class InventoryWorldDeletionMixin {
    @Unique private static final Logger spotlight$inventoryLog = LoggerFactory.getLogger("spotlight-inventory");
    @Unique private Path spotlight$deletingWorldRoot;
    @Unique private String spotlight$deletingWorldId;

    @Shadow public abstract Path getLevelPath(LevelResource resource);

    @Inject(method = "deleteLevel()V", at = @At("HEAD"))
    private void spotlight$captureInventoryIdentity(CallbackInfo ci) {
        spotlight$deletingWorldRoot = null;
        spotlight$deletingWorldId = null;
        try {
            Path root = getLevelPath(LevelResource.ROOT);
            String id = InventoryWorldIdentityKt.readInventoryWorldId(root);
            spotlight$deletingWorldRoot = root;
            spotlight$deletingWorldId = id;
        } catch (Exception failure) {
            spotlight$inventoryLog.warn(
                "Cannot read world inventory identity; cache cleanup skipped. Check .spotlight-inventory-id, save permissions and symlinks. Vanilla deletion will continue.",
                failure
            );
        }
    }

    @Inject(method = "deleteLevel()V", at = @At("RETURN"))
    private void spotlight$cleanupInventoryCache(CallbackInfo ci) {
        Path root = spotlight$deletingWorldRoot;
        String id = spotlight$deletingWorldId;
        spotlight$deletingWorldRoot = null;
        spotlight$deletingWorldId = null;
        if (root == null || id == null) return;
        try {
            InventoryWorldIdentityKt.deleteInventoryWorldCache(net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir(), root, id);
        } catch (Exception failure) {
            spotlight$inventoryLog.warn(
                "World deletion returned, but inventory cache cleanup failed for {}. Check config/spotlight/inventory-index permissions and symlinks; vanilla deletion is unaffected.",
                root, failure
            );
        }
    }
}
