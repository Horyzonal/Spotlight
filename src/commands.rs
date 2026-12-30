//! Command catalog and execution outcomes. Pure logic: no host calls here;
//! the coordinator turns [`Outcome`] into toasts / `send_chat` / `open_chat`.
//!
//! Catalog = the phase-2 entries + R2 spec built-ins and SDK-backed graphics reads.
//! Host-dependent commands remain unavailable when the SDK cannot safely provide them.
//! Screen routes are handled by the coordinator after access checks.

use crate::permissions::{self, Access};
use crate::world;

// Kept here so these owned files compile without changing screens/mod.rs.
#[path = "screens/mods.rs"]
pub mod mods;
#[path = "screens/diagnostics.rs"]
pub mod diagnostics;
#[path = "screens/quit.rs"]
pub mod quit;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CmdKind {
    Local,
    Vanilla,
}

/// Port of `CommandInput` (platform/Spotlight.kt L25).
// so the input-stage contract matches the spec.
#[allow(dead_code)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Input {
    None,
    Item,
    ItemQuantity,
    Number,
    Entity,
    Block,
    Location,
}

#[derive(Debug, Clone, Copy)]
pub struct CommandDef {
    pub name: &'static str,
    pub description: &'static str,
    pub kind: CmdKind,
    pub input: Input,
    pub access: Access,
    /// `unavailable = ::worldUnavailable` in the Kotlin source.
    pub world_only: bool,
}

const fn cmd(name: &'static str, description: &'static str, kind: CmdKind) -> CommandDef {
    CommandDef { name, description, kind, input: Input::None, access: Access::DEFAULT, world_only: false }
}

const fn world_cmd(name: &'static str, description: &'static str) -> CommandDef {
    CommandDef { world_only: true, ..cmd(name, description, CmdKind::Local) }
}

const fn menu_cmd(name: &'static str, description: &'static str) -> CommandDef {
    CommandDef { access: Access::MENU_SAFE, ..cmd(name, description, CmdKind::Local) }
}

const fn op2_cmd(name: &'static str, description: &'static str) -> CommandDef {
    CommandDef { access: Access::OP2, world_only: true, ..cmd(name, description, CmdKind::Local) }
}

const fn creative_cmd(name: &'static str, description: &'static str) -> CommandDef {
    CommandDef { access: Access::CREATIVE, world_only: true, ..cmd(name, description, CmdKind::Local) }
}

static CATALOG: &[CommandDef] = &[
    // --- phase-2 entries (kept verbatim for palette/lib compatibility) ---
    CommandDef { access: Access::MENU_SAFE, ..cmd("about", "Spotlight info", CmdKind::Local) },
    cmd("help", "Usage hint", CmdKind::Local),
    cmd("gamemode", "Switch game mode", CmdKind::Vanilla),
    CommandDef { input: Input::Location, world_only: true, ..cmd("tp", "Teleport", CmdKind::Local) },
    cmd("give", "Give items", CmdKind::Vanilla),
    cmd("time", "Set world time", CmdKind::Vanilla),
    cmd("weather", "Set weather", CmdKind::Vanilla),
    cmd("effect", "Status effects", CmdKind::Vanilla),
    cmd("enchant", "Enchant held item", CmdKind::Vanilla),
    cmd("summon", "Spawn entity", CmdKind::Vanilla),
    cmd("kill", "Kill entities", CmdKind::Vanilla),
    cmd("clear", "Clear inventory", CmdKind::Vanilla),
    cmd("difficulty", "Set difficulty", CmdKind::Vanilla),
    // integrated-server seed read this SDK pin does not expose.
    CommandDef { world_only: true, ..cmd("seed", "Show world seed", CmdKind::Vanilla) },
    cmd("list", "List players", CmdKind::Vanilla),
    cmd("msg", "Private message", CmdKind::Vanilla),
    cmd("me", "Emote action", CmdKind::Vanilla),
    // --- R2 spec built-ins (features-core §2) ---

    menu_cmd("notifications", "View recent Spotlight notifications"),
    world_cmd("tasks", "View/stop background searches"),
    world_cmd("look", "Face locations, coords, heads, directions"),
    CommandDef { input: Input::Entity, ..world_cmd("find_entities", "Persistent entity search") },
    CommandDef { input: Input::Block, ..world_cmd("find_blocks", "Persistent nearest-block search") },
    world_cmd("sync_locations", "Sync location adapters"),
    world_cmd("add_location", "Save current/looked-at/entered coords"),
    world_cmd("spawn_location", "Teleport to saved spawn"),
    CommandDef { input: Input::Item, ..cmd("copy_item_id", "Copy registry item id", CmdKind::Local) },
    CommandDef { input: Input::ItemQuantity, ..creative_cmd("creative_give", "Creative give (one stack per request)") },
    CommandDef { input: Input::ItemQuantity, ..op2_cmd("command_give", "Give via /give (server permission)") },
    CommandDef { input: Input::Item, ..world_cmd("find_inventory", "List matching inventory stacks") },
    world_cmd("copy_coordinates", "Copy player coordinates"),
    world_cmd("uuid", "Player/entity UUID copy"),
    world_cmd("ping", "Visual ping and player list"),
    op2_cmd("gamemode_survival", "Switch to survival"),
    op2_cmd("gamemode_creative", "Switch to creative"),
    op2_cmd("gamemode_adventure", "Switch to adventure"),
    op2_cmd("gamemode_spectator", "Switch to spectator"),
    menu_cmd("settings", "Spotlight settings"),
    menu_cmd("macros", "Manage macros"),
    menu_cmd("custom_commands", "Manage custom command bundles"),
    menu_cmd("minecraft_settings", "Vanilla options screen"),
    cmd("extensions_catalog", "Modrinth catalog link", CmdKind::Local),
    world_cmd("light_level", "Sky/block light at player"),
    world_cmd("biome", "Biome id at player position"),
    world_cmd("chunk_info", "Chunk/section/region coordinates"),
    world_cmd("dimension_info", "Dimension id and build height"),
    world_cmd("world_time", "Day count and world clocks"),
    world_cmd("moon_phase", "Moon phase and days until full moon"),
    world_cmd("local_difficulty", "Local difficulty and inhabited time"),
    world_cmd("smelt_time", "Estimate smelting time by quantity and furnace type"),
    world_cmd("heightmap", "Column heightmap heights"),
    world_cmd("facing", "Cardinal direction, yaw, pitch"),
    world_cmd("position", "Precise XYZ/block/eye position"),
    menu_cmd("fps", "Client FPS"),
    menu_cmd("fov", "Client field of view"),
    menu_cmd("gamma", "Client brightness setting"),
    menu_cmd("join_server", "Browse saved servers (unavailable in Horizon)"),
    menu_cmd("memory", "Client memory statistics"),
    menu_cmd("mods", "Loaded mods"),
    menu_cmd("shutdown", "Quit Minecraft after confirmation (native only)"),
    world_cmd("player_info", "Health, hunger, XP, gamemode"),
    world_cmd("targeted_block", "Looked-at block details"),
    world_cmd("targeted_entity", "Looked-at entity details"),
    world_cmd("effects", "Active status effects"),
    world_cmd("connection", "Connection information"),
    world_cmd("server_plugins", "Inferred server plugins"),
    cmd("text_editor", "Gradients/rainbow/name/lore", CmdKind::Local),
    cmd("copy_item_data", "Held item component JSON", CmdKind::Local),
    cmd("clear_item_name", "Remove held item custom name", CmdKind::Local),
    cmd("clear_item_lore", "Remove held item lore", CmdKind::Local),
    op2_cmd("fill", "Region fill screen"),
    op2_cmd("clone", "Region clone screen"),
    cmd("snake", "Snake game", CmdKind::Local),
    cmd("dino", "Dino game", CmdKind::Local),
    cmd("2048", "2048 game", CmdKind::Local),
    cmd("tetris", "Tetris game", CmdKind::Local),
    creative_cmd("banner_editor", "Banner pattern editor"),
    world_cmd("recipes", "Crafting recipe browser"),
    menu_cmd("sound_manager", "Stop/play sounds"),
    menu_cmd("music_player", "Music search and loop"),
    menu_cmd("current_song", "Now playing controls"),
    menu_cmd("themes", "Theme picker"),
    cmd("unbreakable", "Set unbreakable on held item", CmdKind::Local),
    creative_cmd("kits", "Inventory kit save/restore"),
    creative_cmd("client_chest", "54-slot client storage pages"),
    CommandDef { access: Access::CREATIVE, ..cmd("item_archive", "Observed modified stacks", CmdKind::Local) },
    cmd("wiki", "minecraft.wiki search", CmdKind::Local),
    cmd("clipboard_history", "Spotlight clipboard history", CmdKind::Local),
    world_cmd("chat", "DM and encrypted chat"),
    cmd("emoji", "Emoji search/copy", CmdKind::Local),
    cmd("head_database", "Online head catalog", CmdKind::Local),
    cmd("server_heads", "Client-visible heads", CmdKind::Local),
    cmd("player_skull", "Player skull resolve", CmdKind::Local),
    creative_cmd("enchants", "Enchant past vanilla limits"),
    // Current commands/developerTools.kt and commands/diagnostics.kt IDs.
    cmd("inspector", "Inspect held item and looked-at block/entity (read-only)", CmdKind::Local),
    world_cmd("registry", "Search loaded block, item, sound, effect and component IDs"),
    world_cmd("components", "Compare default and held item components (read-only)"),
    cmd("keybinds", "Search registered bindings, unbound keys and conflicts", CmdKind::Local),
    cmd("translations", "Look up an exact current-language translation key", CmdKind::Local),
    cmd("resources", "List resource IDs; pack provider names unavailable", CmdKind::Local),
    menu_cmd("performance", "Read-only FPS and last frame time; heap/TPS unavailable"),
    menu_cmd("diagnostics", "Session numeric diagnostics; no query text"),
    menu_cmd("report", "Prepare a privacy-scrubbed local report; no upload"),
    menu_cmd("safe_mode", "Toggle session safe mode; saved customizations unchanged"),
    world_cmd("inventory_search", "Search inventory and visited containers"),
    world_cmd("death_history", "View recent death locations"),
    menu_cmd("screenshots", "Capture screenshots and open the screenshots folder"),
    world_cmd("player_notes", "View and edit player notes"),
    world_cmd("world_notes", "View and edit world notes"),
    world_cmd("copy_location_formats", "Copy coordinates in different formats"),
    menu_cmd("calculators", "Explore utility calculators"),
];

pub fn catalog() -> &'static [CommandDef] {
    CATALOG
}

#[allow(dead_code)]
pub fn find(name: &str) -> Option<&'static CommandDef> {
    catalog().iter().find(|c| c.name == name)
}

/// Port of `builtInAliases` (Spotlight.kt L224-229); trim+lowercase as fallbackAlias does.
#[allow(dead_code)]
pub fn builtin_alias(token: &str) -> Option<&'static str> {
    match token.trim().to_lowercase().as_str() {
        "gms" | "gm0" => Some("gamemode_survival"),
        "gmc" | "gm1" => Some("gamemode_creative"),
        "gma" | "gm2" => Some("gamemode_adventure"),
        "gmsp" | "gm3" => Some("gamemode_spectator"),
        _ => None,
    }
}

/// New routes are separate from Outcome to preserve existing exhaustive matches.
/// Integration (app/lib/palette/settings intentionally untouched):
/// - After unavailable_reason, check utility_screen before execute_checked.
/// - Mods: mods::ModsScreen::new(mods::loaded_mods(host.loaded_mod_ids(), &host.mods())).
/// - Quit: quit::QuitScreen::new(); allow it and Mods/Performance/Diagnostics/Report in menus.
/// - Diagnostics(tool): DiagnosticsScreen::new(tool, read_data(tool, host, "", &metrics)).
///   Both names live in commands::diagnostics; missing numeric instrumentation stays None.
/// - Route key/ch/click/scroll/draw to the new instances. Back restores the parent.
/// - Drain pending_open_url after link confirmation; pending_quit calls native-only
///   request_client_quit, then quit_result(bool). Do not close the parent on refusal.
/// - Drain pending_refresh with read_data(tool(), host, query(), &metrics), then set_data;
///   pending_clipboard in the input hook; pending_report via owned ConfigFiles, then
///   report_result. Never put developer text/world state into diagnostic reports.
/// - No Outcome variants added. Existing callers get an honest unwired-route toast.
/// - Palette test down_clamps_and_scrolls must use catalog().len(), not 100 presses.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UtilityScreen {
    Mods,
    Quit,
    Diagnostics(diagnostics::Tool),
}

pub fn utility_screen(id: &str) -> Option<UtilityScreen> {
    match id {
        "mods" => Some(UtilityScreen::Mods),
        "shutdown" => Some(UtilityScreen::Quit),
        _ => diagnostics::Tool::from_command(id).map(UtilityScreen::Diagnostics),
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Outcome {
    Toast(String),
    Send(String),
    OpenChat(String),
    Copy(String),
    None,
}

/// Ungated execution (phase-2 entry point, still used by lib.rs). World-read
/// commands need [`execute_checked`] with a snapshot.
pub fn execute(def: &CommandDef, args: &str) -> Outcome {
    available_outcome(def, dispatch(def, args, None))
}

/// Gated execution: access gates (fail-closed), world gate, then dispatch with
/// world reads. Coordinator calls this with `world::Snapshot::read(host)`.
pub fn execute_checked(def: &CommandDef, args: &str, snap: &world::Snapshot) -> Outcome {
    if let Some(reason) = unavailable_reason(def, snap) {
        return Outcome::Toast(reason);
    }
    available_outcome(def, dispatch(def, args, Some(snap)))
}

pub fn unavailable_reason(def: &CommandDef, snap: &world::Snapshot) -> Option<String> {
    let ctx = permissions::Ctx {
        in_menu: !snap.in_world,
        // These built-ins issue server commands; the server checks their authority.
        permission_granted: snap.permission_level.is_none() || permissions::permission_granted(def.access.min_permission, snap.permission_level),
        gamemode: snap.gamemode,
    };
    if let Some(reason) = permissions::access_reason(def.access, &ctx) {
        return Some(reason);
    }
    permissions::world_unavailable(def.world_only, snap.in_world).map(str::to_string)
        .or_else(|| (def.name == "enchants" && snap.held_item != Some(true)).then(|| "Hold an item".to_string()))
}

fn available_outcome(def: &CommandDef, outcome: Outcome) -> Outcome {
    if outcome == Outcome::None {
        Outcome::Toast(format!("{} unavailable", def.name))
    } else {
        outcome
    }
}

fn dispatch(def: &CommandDef, args: &str, snap: Option<&world::Snapshot>) -> Outcome {
    match def.kind {
        CmdKind::Vanilla => {
            let args = args.trim();
            if args.is_empty() {
                Outcome::OpenChat(format!("/{} ", def.name))
            } else {
                Outcome::Send(format!("/{} {}", def.name, args))
            }
        }
        CmdKind::Local => match def.name {
            "about" => Outcome::Toast(
                "Spotlight 1.2.0 — by Horyzon\nhory.zone · codeberg.org/horyzon/Spotlight".to_string(),
            ),
            "help" => Outcome::Toast("Enter runs · / sends raw command".to_string()),
            "join_server" => Outcome::Toast("join_server unavailable: SDK does not expose saved servers; title requests require the title main page".to_string()),
            "memory" => Outcome::Toast("memory unavailable: SDK exposes no client memory statistics".to_string()),
            "safe_mode" => Outcome::Toast("Safe mode is a session action handled by Spotlight".into()),
            name if utility_screen(name).is_some() => Outcome::Toast(format!("{name}: utility screen route not connected by coordinator")),
            "fov" | "gamma" => match snap.and_then(|s| s.graphics) {
                Some((fov, brightness)) if fov.is_finite() && brightness.is_finite() => {
                    if def.name == "fov" {
                        Outcome::Toast(format!("FOV: {:.0}°", fov))
                    } else {
                        Outcome::Toast(format!("Brightness: {:.0}%", brightness * 100.0))
                    }
                }
                _ => Outcome::Toast(format!("{} unavailable", def.name)),
            },
            "gamemode_survival" => Outcome::Send("/gamemode survival".to_string()),
            "gamemode_creative" => Outcome::Send("/gamemode creative".to_string()),
            "gamemode_adventure" => Outcome::Send("/gamemode adventure".to_string()),
            "gamemode_spectator" => Outcome::Send("/gamemode spectator".to_string()),
            "command_give" => {
                let args = args.trim();
                if args.is_empty() {
                    Outcome::OpenChat("/give @s ".to_string())
                } else {
                    Outcome::Send(format!("/give @s {}", args))
                }
            }
            "extensions_catalog" => {
                Outcome::Toast("https://modrinth.com/mods?g=categories:fabric".to_string())
            }
            "copy_item_id" => {
                let args = args.trim();
                if args.is_empty() {
                    Outcome::Toast("Item ID unavailable: selected item data is not supported by the SDK".to_string())
                } else {
                    Outcome::Copy(args.to_string())
                }
            }
            _ => match snap {
                Some(s) => local_world(def.name, args, s),
                None => Outcome::None,
            },
        },
    }
}

/// Local commands answered from world reads (`reportDebug` → toast text).
fn local_world(name: &str, args: &str, s: &world::Snapshot) -> Outcome {
    let pos = s.position;
    let block = pos.map(world::block_pos);
    match name {
        "fps" => s.fps
            .filter(|fps| fps.is_finite() && *fps >= 0.0)
            .map(|fps| Outcome::Toast(format!("FPS: {:.0} frames/s", fps)))
            .unwrap_or(Outcome::None),
        "heightmap" => {
            if !s.loaded {
                return Outcome::Toast("Current chunk is not loaded".to_string());
            }
            match block {
                Some(b) => {
                    let values = ["WORLD_SURFACE", "MOTION_BLOCKING", "OCEAN_FLOOR"].into_iter()
                        .zip(s.heightmaps).map(|(name, height)| format!("{}={}", name,
                            height.map(|y| y.to_string()).unwrap_or_else(|| "unavailable on client".to_string())))
                        .collect::<Vec<_>>().join("; ");
                    Outcome::Toast(format!("Heightmap: column X/Z={}, {}; highest occupied Y (not first air Y): {}", b[0], b[2], values))
                }
                None => Outcome::None,
            }
        }
        "connection" => match s.connection {
            Some((integrated, latency)) => Outcome::Toast(format!(
                "Connection information: kind={}; latency={}; server brand=unavailable; server address omitted",
                if integrated { "integrated server" } else { "remote server" },
                latency.map(|ms| format!("{ms} ms (server-supplied player-list latency, not a live probe)"))
                    .unwrap_or_else(|| "unavailable".to_string()),
            )),
            None => Outcome::None,
        },
        "copy_coordinates" => pos
            .map(|p| Outcome::Copy(world::coordinates(p)))
            .unwrap_or(Outcome::None),
        "chunk_info" => block
            .map(|b| Outcome::Toast(format!("Chunk info: {}", world::chunk_info(b[0], b[1], b[2]))))
            .unwrap_or(Outcome::None),
        "dimension_info" => match (&s.dimension, s.build_height) {
            (Some(d), Some((min_y, height))) => {
                Outcome::Toast(format!("Dimension info: {}", world::dimension_report(d, min_y, height)))
            }
            _ => Outcome::None,
        },
        "world_time" => s.clock
            .map(|(game, day)| Outcome::Toast(format!("World time: {}", world::world_time_report(game, day))))
            .unwrap_or(Outcome::None),
        "moon_phase" => s.clock
            .map(|(_, day)| Outcome::Toast(format!("Moon phase: {}", world::moon_phase_report(day))))
            .unwrap_or_else(|| Outcome::Toast("Moon phase unavailable: world clock unavailable".to_string())),
        "local_difficulty" => Outcome::Toast("Local difficulty unavailable: SDK does not expose chunk inhabited time".to_string()),
        "facing" => s.yaw_pitch
            .map(|(yaw, pitch)| Outcome::Toast(format!("Facing direction: {}", world::facing_report(yaw, pitch))))
            .unwrap_or(Outcome::None),
        "position" => pos
            .map(|p| Outcome::Toast(format!("Position details: {}", world::position_report(p, s.eye_height))))
            .unwrap_or(Outcome::None),
        "light_level" => {
            if !s.loaded {
                return Outcome::Toast("Current chunk is not loaded".to_string());
            }
            match (block, s.sky_light, s.block_light) {
                (Some(b), Some(sky), Some(bl)) => {
                    Outcome::Toast(format!("Light level: {}", world::light_report(b, sky, bl)))
                }
                _ => Outcome::None,
            }
        }
        "biome" => {
            if !s.loaded {
                return Outcome::Toast("Current chunk is not loaded".to_string());
            }
            match (block, &s.biome) {
                (Some(b), Some(id)) => Outcome::Toast(format!("Biome: {}", world::biome_report(id, b))),
                (Some(_), None) => Outcome::Toast("Biome: Unregistered biome".to_string()),
                _ => Outcome::None,
            }
        }
        "player_info" => match (s.health, s.food, s.experience) {
            (Some(h), Some(f), Some(x)) => Outcome::Toast(format!(
                "Player information: {}",
                world::player_info_report(h, f, x, s.gamemode.map(|m| m.name()).unwrap_or("unavailable")),
            )),
            _ => Outcome::Toast("Player information unavailable".to_string()),
        },
        "effects" => Outcome::Toast(format!("Active status effects: {}", world::effects_report(&s.effects))),
        "uuid" => s.uuid
            .map(|u| Outcome::Toast(format!("UUID: {}", world::uuid_string(u))))
            .unwrap_or(Outcome::None),
        "find_inventory" => {
            let id = args.trim();
            if id.is_empty() {
                return Outcome::None;
            }
            if !s.inventory_available {
                return Outcome::Toast("Inventory unavailable".to_string());
            }
            let matches: Vec<String> = s.inventory.iter()
                .filter(|(item, _)| item == id)
                .map(|(_, count)| format!("×{}", count))
                .collect();
            if matches.is_empty() {
                Outcome::Toast("Item not found in inventory".to_string())
            } else {
                Outcome::Toast(format!("{}: {}", id, matches.join(", ")))
            }
        }
        "targeted_block" => match &s.target_block {
            Some((b, state)) => Outcome::Toast(format!(
                "Targeted block: {}; block={}, {}, {}", state, b[0], b[1], b[2],
            )),
            None => Outcome::Toast("No block target in loaded chunks within reach".to_string()),
        },
        "targeted_entity" => match &s.target_entity {
            Some((name, p, health)) => {
                let health = match health {
                    Some((h, max)) => format!("{}/{}", h, max),
                    None => "not applicable (non-living entity)".to_string(),
                };
                Outcome::Toast(format!(
                    "Targeted entity: {}; XYZ={:.3}, {:.3}, {:.3}; health={}",
                    name, p[0], p[1], p[2], health,
                ))
            }
            None => Outcome::Toast("No unobstructed entity target in loaded chunks within reach".to_string()),
        },
        _ => Outcome::None,
    }
}

/// A query that is already a raw command (`/...`) bypasses the catalog.
pub fn slash_passthrough(query: &str) -> Option<String> {
    if query.starts_with('/') && query.len() > 1 {
        Some(query.to_string())
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn def(name: &str) -> &'static CommandDef {
        find(name).unwrap()
    }

    fn snap(in_world: bool) -> world::Snapshot {
        world::Snapshot { in_world, ..Default::default() }
    }

    const LEGACY: [&str; 17] = [
        "about", "help", "gamemode", "tp", "give", "time", "weather", "effect", "enchant",
        "summon", "kill", "clear", "difficulty", "seed", "list", "msg", "me",
    ];

    /// R2 spec ids, including SDK-backed graphics reads.
    const SPEC: [&str; 65] = [
        "about", "tasks", "look", "find_entities", "find_blocks", "tp", "sync_locations",
        "add_location", "spawn_location", "copy_item_id", "creative_give", "command_give",
        "find_inventory", "copy_coordinates", "seed", "uuid", "gamemode_survival",
        "gamemode_creative", "gamemode_adventure", "gamemode_spectator", "settings",
        "minecraft_settings", "extensions_catalog", "light_level", "biome", "chunk_info",
        "dimension_info", "world_time", "heightmap", "facing", "position", "fps",
        "player_info", "targeted_block", "targeted_entity", "effects", "connection",
        "server_plugins", "text_editor", "copy_item_data", "clear_item_name",
        "clear_item_lore", "fill", "clone", "snake", "dino", "2048", "tetris",
        "banner_editor", "recipes", "sound_manager", "music_player", "current_song",
        "themes", "unbreakable", "kits", "client_chest", "item_archive", "wiki", "chat",
        "emoji", "head_database", "server_heads", "player_skull", "enchants",
    ];

    #[test]
    fn latest_utility_ids_and_routes() {
        for name in ["inspector", "registry", "components", "keybinds", "translations", "resources"] {
            assert!(find(name).is_some(), "missing Java developer utility: {name}");
            assert!(utility_screen(name).is_some());
            assert!(unavailable_reason(def(name), &snap(false)).is_some());
        }
        for name in ["performance", "diagnostics", "report", "safe_mode"] {
            assert!(def(name).access.menu_safe);
            assert!(unavailable_reason(def(name), &snap(false)).is_none());
        }
        assert_eq!(utility_screen("shutdown"), Some(UtilityScreen::Quit));
        assert_eq!(utility_screen("mods"), Some(UtilityScreen::Mods));
        assert_eq!(utility_screen("safe_mode"), None);
        assert!(matches!(execute(def("safe_mode"), ""), Outcome::Toast(t) if t.contains("session action")));
    }

    #[test]
    fn catalog_shape() {
        assert!(catalog().len() >= 70);
        for name in ["inventory_search", "death_history", "screenshots", "player_notes", "world_notes", "copy_location_formats", "calculators"] {
            assert_eq!(catalog().iter().filter(|def| def.name == name).count(), 1, "{name}");
        }
        let smelt = def("smelt_time");
        assert!(smelt.world_only);
        assert_eq!(smelt.input, Input::None);
        assert_eq!(smelt.kind, CmdKind::Local);
        assert!(def("notifications").access.menu_safe);
        for (i, name) in LEGACY.iter().enumerate() {
            assert_eq!(catalog()[i].name, *name);
        }
        for name in SPEC {
            assert!(find(name).is_some(), "missing spec command {name}");
        }
        for name in ["fov", "gamma", "join_server", "memory", "mods", "shutdown"] {
            assert!(find(name).is_some(), "missing requested command {name}");
        }
        // No duplicate names.
        for (i, a) in catalog().iter().enumerate() {
            assert!(!catalog()[i + 1..].iter().any(|b| b.name == a.name), "dup {}", a.name);
        }
    }

    #[test]
    fn inventory_unavailable_is_not_empty() {
        let mut s = snap(true);
        assert_eq!(execute_checked(def("find_inventory"), "minecraft:stone", &s), Outcome::Toast("Inventory unavailable".into()));
        s.inventory_available = true;
        assert_eq!(execute_checked(def("find_inventory"), "minecraft:stone", &s), Outcome::Toast("Item not found in inventory".into()));
        s.inventory.push(("minecraft:stone".into(), 5));
        assert_eq!(execute_checked(def("find_inventory"), "minecraft:stone", &s), Outcome::Toast("minecraft:stone: ×5".into()));
    }

    #[test]
    fn gates_match_spec() {
        assert!(def("about").access.menu_safe);
        assert!(def("settings").access.menu_safe);
        assert_eq!(def("command_give").access.min_permission, 2);
        assert_eq!(def("fill").access.min_permission, 2);
        assert_eq!(def("gamemode_survival").access.min_permission, 2);
        assert_eq!(def("creative_give").access.gamemode, Some(mod_api::GameMode::Creative));
        assert_eq!(def("kits").access.gamemode, Some(mod_api::GameMode::Creative));
        assert!(def("chunk_info").world_only);
        assert!(!def("snake").world_only);
    }

    #[test]
    fn checked_gates_fail_closed() {
        // Menu blocks non-menuSafe commands.
        assert_eq!(execute_checked(def("chunk_info"), "", &snap(false)), Outcome::Toast("Only available in a world".into()));
        // menuSafe passes even in menu.
        let s = snap(false);
        assert_eq!(execute_checked(def("about"), "", &s), Outcome::Toast("Spotlight 1.2.0 — by Horyzon\nhory.zone · codeberg.org/horyzon/Spotlight".into()));
        // The client cannot read operator levels; the server authorizes these commands.
        assert_eq!(execute_checked(def("gamemode_creative"), "", &snap(true)), Outcome::Send("/gamemode creative".into()));
        let mut known = snap(true);
        known.permission_level = Some(1);
        assert_eq!(execute_checked(def("gamemode_creative"), "", &known), Outcome::Toast("Requires permission level 2".into()));
        known.permission_level = Some(4);
        assert_eq!(execute_checked(def("gamemode_creative"), "", &known), Outcome::Send("/gamemode creative".into()));
        // Gamemode gate.
        let mut s = snap(true);
        s.gamemode = Some(mod_api::GameMode::Survival);
        assert_eq!(execute_checked(def("creative_give"), "", &s), Outcome::Toast("Requires creative mode".into()));
        s.gamemode = Some(mod_api::GameMode::Creative);
        assert_eq!(execute_checked(def("creative_give"), "", &s), Outcome::Toast("creative_give unavailable".into()));
    }

    #[test]
    fn world_facts() {
        let mut s = snap(true);
        assert_eq!(execute_checked(def("moon_phase"), "", &snap(false)), Outcome::Toast("Only available in a world".into()));
        assert_eq!(execute_checked(def("moon_phase"), "", &s), Outcome::Toast("Moon phase unavailable: world clock unavailable".into()));
        s.clock = Some((123, -1));
        assert_eq!(execute_checked(def("moon_phase"), "", &s), Outcome::Toast("Moon phase: Waxing gibbous; 1 Minecraft days until next full moon".into()));
        assert_eq!(execute_checked(def("local_difficulty"), "", &s), Outcome::Toast("Local difficulty unavailable: SDK does not expose chunk inhabited time".into()));
    }

    #[test]
    fn local_world_reads() {
        let mut s = snap(true);
        s.position = Some([17.5, 64.0, -3.2]);
        match execute_checked(def("chunk_info"), "", &s) {
            Outcome::Toast(t) => assert!(t.contains("chunk X/Z=1, -1")),
            other => panic!("expected toast, got {other:?}"),
        }
        match execute_checked(def("copy_coordinates"), "", &s) {
            Outcome::Copy(t) => assert_eq!(t, "17.50 64.00 -3.20"),
            other => panic!("expected toast, got {other:?}"),
        }
        // Unloaded chunk → light/biome refuse.
        assert_eq!(execute_checked(def("light_level"), "", &s), Outcome::Toast("Current chunk is not loaded".into()));
        s.loaded = true;
        s.sky_light = Some(15);
        s.block_light = Some(0);
        match execute_checked(def("light_level"), "", &s) {
            Outcome::Toast(t) => assert!(t.contains("sky=15; block=0; max(sky, block)=15")),
            other => panic!("expected toast, got {other:?}"),
        }
        // Missing reads are reported.
        assert_eq!(execute_checked(def("world_time"), "", &s), Outcome::Toast("world_time unavailable".into()));
    }

    #[test]
    fn sdk_frame_and_connection_reads() {
        let mut s = snap(true);
        s.fps = Some(59.8);
        s.graphics = Some((90.0, 0.5));
        assert_eq!(execute_checked(def("fov"), "", &s), Outcome::Toast("FOV: 90°".into()));
        assert_eq!(execute_checked(def("gamma"), "", &s), Outcome::Toast("Brightness: 50%".into()));
        s.connection = Some((false, Some(42)));
        assert_eq!(execute_checked(def("fps"), "", &s), Outcome::Toast("FPS: 60 frames/s".into()));
        let Outcome::Toast(report) = execute_checked(def("connection"), "", &s) else { panic!("expected connection report") };
        assert!(report.contains("kind=remote server"));
        assert!(report.contains("42 ms (server-supplied"));
        assert!(report.contains("server address omitted"));
        s.position = Some([1.0, 64.0, -2.0]);
        s.loaded = true;
        s.heightmaps = [Some(70), None, Some(60)];
        assert_eq!(execute_checked(def("heightmap"), "", &s), Outcome::Toast("Heightmap: column X/Z=1, -2; highest occupied Y (not first air Y): WORLD_SURFACE=70; MOTION_BLOCKING=unavailable on client; OCEAN_FLOOR=60".into()));
        s.loaded = false;
        assert_eq!(execute_checked(def("heightmap"), "", &s), Outcome::Toast("Current chunk is not loaded".into()));
        s.connection = Some((true, None));
        let Outcome::Toast(report) = execute_checked(def("connection"), "", &s) else { panic!("expected connection report") };
        assert!(report.contains("kind=integrated server; latency=unavailable"));
        s.fps = Some(f32::NAN);
        assert_eq!(execute_checked(def("fps"), "", &s), Outcome::Toast("fps unavailable".into()));
        assert_eq!(execute_checked(def("fps"), "", &snap(false)), Outcome::Toast("fps unavailable".into()));
        assert_eq!(execute_checked(def("connection"), "", &snap(false)), Outcome::Toast("Only available in a world".into()));
    }

    #[test]
    fn unsupported_commands_and_missing_input_report_unavailable() {
        let s = snap(true);
        for (name, reason) in [
            ("join_server", "join_server unavailable: SDK does not expose saved servers; title requests require the title main page"),
            ("memory", "memory unavailable: SDK exposes no client memory statistics"),
            ("mods", "mods: utility screen route not connected by coordinator"),
            ("shutdown", "shutdown: utility screen route not connected by coordinator"),
        ] {
            assert_eq!(execute_checked(def(name), "", &s), Outcome::Toast(reason.into()));
        }
        for name in ["fps", "find_inventory"] {
            assert_eq!(execute_checked(def(name), "", &s), Outcome::Toast(format!("{name} unavailable")));
        }
        assert_eq!(execute(def("fps"), ""), Outcome::Toast("fps unavailable".into()));
        assert_eq!(execute_checked(def("copy_item_id"), "", &s), Outcome::Toast("Item ID unavailable: selected item data is not supported by the SDK".into()));
        assert_eq!(execute_checked(def("copy_item_id"), " minecraft:stone ", &s), Outcome::Copy("minecraft:stone".into()));
    }

    #[test]
    fn vanilla_server_outcomes() {
        assert_eq!(execute(def("gamemode_survival"), ""), Outcome::Send("/gamemode survival".into()));
        assert_eq!(execute(def("command_give"), "minecraft:stone 64"), Outcome::Send("/give @s minecraft:stone 64".into()));
        assert_eq!(execute(def("command_give"), "  "), Outcome::OpenChat("/give @s ".into()));
    }

    #[test]
    fn aliases() {
        assert_eq!(builtin_alias(" GMC "), Some("gamemode_creative"));
        assert_eq!(builtin_alias("gm3"), Some("gamemode_spectator"));
        assert_eq!(builtin_alias("nope"), None);
    }

    #[test]
    fn local_outcomes() {
        assert_eq!(
            execute(def("about"), ""),
            Outcome::Toast("Spotlight 1.2.0 — by Horyzon\nhory.zone · codeberg.org/horyzon/Spotlight".to_string())
        );
        match execute(def("help"), "ignored") {
            Outcome::Toast(s) => assert!(!s.is_empty()),
            other => panic!("expected toast, got {other:?}"),
        }
    }

    #[test]
    fn vanilla_with_args_sends() {
        assert_eq!(
            execute(def("gamemode"), "  creative  "),
            Outcome::Send("/gamemode creative".to_string())
        );
        assert_eq!(execute(def("tp"), "0 64 0"), Outcome::Toast("tp unavailable".into()));
    }

    #[test]
    fn vanilla_empty_args_opens_chat() {
        assert_eq!(execute(def("give"), ""), Outcome::OpenChat("/give ".to_string()));
        // Whitespace-only args trim to empty: prefill, don't send a bare command.
        assert_eq!(execute(def("give"), "   "), Outcome::OpenChat("/give ".to_string()));
    }

    #[test]
    fn passthrough() {
        assert_eq!(slash_passthrough(""), None);
        assert_eq!(slash_passthrough("/"), None);
        assert_eq!(slash_passthrough("tp"), None);
        assert_eq!(slash_passthrough("/tp 0 64 0"), Some("/tp 0 64 0".to_string()));
    }
}
