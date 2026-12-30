//! Command access gates, ported from platform/Spotlight.kt (accessError L183-191,
//! accessReason L245-255, worldUnavailable L242-243). Pure logic; fail-closed:
//! unknown levels fail closed unless a caller explicitly defers to the server;
//! unknown game mode never grants access.

use mod_api::GameMode;

/// Port of `CommandAccess` (Spotlight.kt L27-31).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Access {
    pub menu_safe: bool,
    pub min_permission: u8,
    pub gamemode: Option<GameMode>,
}

impl Access {
    pub const DEFAULT: Self = Self { menu_safe: false, min_permission: 0, gamemode: None };
    pub const MENU_SAFE: Self = Self { menu_safe: true, ..Self::DEFAULT };
    pub const OP2: Self = Self { min_permission: 2, ..Self::DEFAULT };
    pub const CREATIVE: Self = Self { gamemode: Some(GameMode::Creative), ..Self::DEFAULT };
}

/// Fail-closed permission grant: `None` (level unknown / no player) never grants.
/// Custom client commands stay blocked when their required level is unknown.
pub fn permission_granted(min_permission: u8, player_level: Option<u8>) -> bool {
    min_permission == 0 || player_level.is_some_and(|level| level >= min_permission)
}

/// The world/player facts `accessReason` decides on.
#[derive(Debug, Clone, Copy)]
pub struct Ctx {
    pub in_menu: bool,
    pub permission_granted: bool,
    pub gamemode: Option<GameMode>,
}

/// Port of `accessReason` — messages verbatim, check order preserved.
pub fn access_reason(access: Access, ctx: &Ctx) -> Option<String> {
    if ctx.in_menu {
        return if access.menu_safe { None } else { Some("Only available in a world".to_string()) };
    }
    if access.min_permission > 0 && !ctx.permission_granted {
        return Some(format!("Requires permission level {}", access.min_permission));
    }
    if let Some(required) = access.gamemode {
        if ctx.gamemode != Some(required) {
            return Some(format!("Requires {} mode", required.name()));
        }
    }
    None
}

/// Port of `worldUnavailable`: commands flagged world-only need a joined world.
pub fn world_unavailable(world_only: bool, in_world: bool) -> Option<&'static str> {
    if world_only && !in_world { Some("Join a world first") } else { None }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ctx(in_menu: bool, granted: bool, gamemode: Option<GameMode>) -> Ctx {
        Ctx { in_menu, permission_granted: granted, gamemode }
    }

    #[test]
    fn menu_blocks_unless_menu_safe() {
        let c = ctx(true, true, None);
        assert_eq!(access_reason(Access::DEFAULT, &c).as_deref(), Some("Only available in a world"));
        assert_eq!(access_reason(Access::MENU_SAFE, &c), None);
        // Menu check runs before permission/gamemode checks.
        assert_eq!(access_reason(Access::OP2, &c).as_deref(), Some("Only available in a world"));
    }

    #[test]
    fn permission_fail_closed() {
        assert!(!permission_granted(2, None));
        assert!(!permission_granted(2, Some(1)));
        assert!(permission_granted(2, Some(2)));
        assert!(permission_granted(2, Some(4)));
        assert!(permission_granted(0, None));
        let c = ctx(false, false, None);
        assert_eq!(access_reason(Access::OP2, &c).as_deref(), Some("Requires permission level 2"));
        assert_eq!(access_reason(Access::OP2, &ctx(false, true, None)), None);
    }

    #[test]
    fn gamemode_gate() {
        let c = ctx(false, true, Some(GameMode::Survival));
        assert_eq!(access_reason(Access::CREATIVE, &c).as_deref(), Some("Requires creative mode"));
        assert_eq!(access_reason(Access::CREATIVE, &ctx(false, true, Some(GameMode::Creative))), None);
        // Unknown current mode fails closed, as Kotlin's null != CREATIVE.
        assert_eq!(access_reason(Access::CREATIVE, &ctx(false, true, None)).as_deref(), Some("Requires creative mode"));
        assert_eq!(access_reason(Access::DEFAULT, &ctx(false, true, None)), None);
    }

    #[test]
    fn creative_and_operator_are_independent() {
        for (mode, level, creative, operator) in [
            (Some(GameMode::Creative), None, true, false),
            (Some(GameMode::Creative), Some(0), true, false),
            (Some(GameMode::Survival), Some(2), false, true),
            (None, Some(4), false, true),
            (None, None, false, false),
        ] {
            let c = ctx(false, permission_granted(2, level), mode);
            assert_eq!(access_reason(Access::CREATIVE, &c).is_none(), creative);
            assert_eq!(access_reason(Access::OP2, &c).is_none(), operator);
        }
    }

    #[test]
    fn world_gate() {
        assert_eq!(world_unavailable(true, false), Some("Join a world first"));
        assert_eq!(world_unavailable(true, true), None);
        assert_eq!(world_unavailable(false, false), None);
    }
}
