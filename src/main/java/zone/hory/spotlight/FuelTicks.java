package zone.hory.spotlight;

import net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt;


public final class FuelTicks {
    private FuelTicks() {}

    public record Resolution(Integer ticks, String reason) {
        public boolean known() { return ticks != null; }
    }

    public static Resolution resolve(ResolvableInt provider) {
        if (provider == null) return new Resolution(null, "No CookingFuel burn-time provider");
        if (provider instanceof ResolvableInt.Constant constant) {
            int ticks = constant.value();
            return ticks > 0
                ? new Resolution(ticks, null)
                : new Resolution(null, "Provider constant is not a positive burn time");
        }
        if (provider instanceof ResolvableInt.Reference reference) {
            return new Resolution(null, "Provider reference " + reference.key().identifier() + " requires loot-context evaluation");
        }
        return new Resolution(null, "Dynamic provider " + provider.getClass().getSimpleName() + " needs LootContext");
    }

}
