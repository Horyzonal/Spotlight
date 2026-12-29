package zone.hory.spotlight.platform

import net.minecraft.world.level.GameType

object AccessCheck {
    @JvmStatic fun main(args: Array<String>) {
        val plain = CommandAccess()
        check(!plain.menuSafe && plain.minPermission == 0 && plain.gamemode == null)
        check(accessReason(plain, inMenu = true, permissionGranted = true, currentGamemode = null) == "Only available in a world")
        check(accessReason(CommandAccess(menuSafe = true), inMenu = true, permissionGranted = false, currentGamemode = null) == null)
        check(accessReason(plain, inMenu = false, permissionGranted = true, currentGamemode = GameType.SURVIVAL) == null)
        val op = CommandAccess(minPermission = 2)
        check(accessReason(op, false, false, GameType.SURVIVAL) == "Requires permission level 2")
        check(accessReason(op, false, true, GameType.SURVIVAL) == null)
        val creative = CommandAccess(gamemode = GameType.CREATIVE)
        check(accessReason(creative, false, true, GameType.SURVIVAL) == "Requires creative mode")
        check(accessReason(creative, false, true, GameType.CREATIVE) == null)
        check(accessReason(CommandAccess(menuSafe = true, minPermission = 4, gamemode = GameType.CREATIVE), true, false, null) == null)
        println("Command access: menu-safe allowlist, permission levels, gamemode gates and precedence passed")
    }
}
