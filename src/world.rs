//! World reads for local commands: one thin host snapshot plus pure helpers.
//! `Snapshot::read` is the only host-touching code; every computation and
//! format below is pure and unit-tested.

use mod_api::{ClientHost, CrosshairTarget, GameMode, LightLayer};

/// A position-preserving inventory slot. Failed serialization is not an empty slot.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InventorySlot {
    Empty,
    Serialized(String),
    SerializationFailed,
}

fn serialize_inventory<T>(slots: Option<Vec<Option<T>>>, serialize: impl Fn(&T) -> Option<String>) -> Option<Vec<InventorySlot>> {
    slots.map(|slots| slots.into_iter().map(|slot| match slot {
        None => InventorySlot::Empty,
        Some(stack) => match serialize(&stack) {
            Some(snbt) => InventorySlot::Serialized(snbt),
            None => InventorySlot::SerializationFailed,
        },
    }).collect())
}

/// Everything the local commands read from the client world in one pass.
/// `None` means the read was unavailable; callers fail closed on it.
#[derive(Default)]
pub struct Snapshot {
    pub in_world: bool,
    pub fps: Option<f32>,
    /// Client graphics preferences exposed by the SDK.
    pub graphics: Option<(f32, f32)>, // (FOV degrees, brightness)
    /// Highest occupied Y for world surface, motion blocking, and ocean floor.
    pub heightmaps: [Option<i32>; 3],
    pub connection: Option<(bool, Option<u32>)>,
    /// Unknown on this client SDK: `player_permission_level` is server-only.
    /// Built-in slash commands defer to the server; custom commands fail closed.
    pub permission_level: Option<u8>,
    pub position: Option<[f64; 3]>,
    pub dimension: Option<String>,
    pub gamemode: Option<GameMode>,
    /// Whether the client's selected main-hand stack is nonempty; None means unavailable.
    pub held_item: Option<bool>,
    /// `(min_y, height)` from `LevelRef::height`; exclusive max_y = min_y + height.
    pub build_height: Option<(i32, i32)>,
    /// `(game_time, day_time)` in ticks.
    pub clock: Option<(i64, i64)>,
    pub yaw_pitch: Option<(f32, f32)>,
    pub eye_height: Option<f32>,
    pub sky_light: Option<i32>,
    pub block_light: Option<i32>,
    pub loaded: bool,
    pub biome: Option<String>,
    /// `(health, max_health, absorption)`.
    pub health: Option<(f32, f32, f32)>,
    /// `(food_level, saturation)`.
    pub food: Option<(i32, f32)>,
    /// `(level, total, progress 0..1)`.
    pub experience: Option<(i32, i32, f32)>,
    /// `(effect id, amplifier, duration ticks)`; duration -1 = infinite. Unsorted.
    pub effects: Vec<(String, i32, i32)>,
    /// Non-empty main inventory stacks in read order, without slot positions.
    pub inventory: Vec<(String, u32)>,
    pub inventory_available: bool,
    /// Codec SNBT in inventory read order; None per stack means serialization failed.
    /// Slot positions are unavailable on the client; never infer them from this list.
    pub inventory_snbt: Option<Vec<Option<String>>>,
    /// Full local inventory, hotbar first; None means the read was unavailable.
    /// Each slot distinguishes empty, serialized, and serialization failure.
    pub inventory_slots: Option<Vec<InventorySlot>>,
    pub uuid: Option<u128>,
    /// Crosshair block: `(pos, serialized state)`. Reach-limited, not the
    /// Kotlin 256-block MacroTargeting ray.
    pub target_block: Option<([i32; 3], String)>,
    /// Crosshair entity: `(name, hit point, health/max if living)`.
    pub target_entity: Option<(String, [f64; 3], Option<(f32, f32)>)>,
}

impl Snapshot {
    pub fn read(host: &dyn ClientHost) -> Self {
        let player = host.local_player();
        if player.is_none() {
            return Self::default();
        }
        let entity = player.map(|p| p.entity());
        let position = entity.and_then(|e| e.position(host));
        let block = position.map(block_pos);
        let level = player.and_then(|p| p.level(host));
        let camera = host.camera();
        let living = entity.and_then(|e| host.living(e));
        let (sky_light, block_light, loaded, biome) = match (level, block) {
            (Some(l), Some(p)) => (
                l.brightness(host, LightLayer::Sky, p),
                l.brightness(host, LightLayer::Block, p),
                l.is_loaded(host, p),
                l.biome_at(host, p),
            ),
            _ => (None, None, false, None),
        };
        let health = living.and_then(|l| Some((l.health(host)?, l.max_health(host)?, l.absorption(host)?)));
        let effects = living
            .and_then(|l| l.effects(host))
            .unwrap_or_default()
            .into_iter()
            .map(|e| (e.id.id(host), e.amplifier, e.duration))
            .collect();
        let inventory_slots = serialize_inventory(host.local_inventory(), |stack| host.item_to_snbt(stack));
        let inventory_read = player.and_then(|p| p.inventory(host));
        let inventory_available = inventory_read.is_some();
        let inventory_snbt = inventory_read.as_ref().map(|stacks| {
            stacks.iter().map(|stack| host.item_to_snbt(stack)).collect()
        });
        let inventory = inventory_read.unwrap_or_default()
            .iter()
            .map(|s| (s.item().id(host), s.count()))
            .collect();
        let (target_block, target_entity) = match host.crosshair_target() {
            Some(CrosshairTarget::Block { pos, state, .. }) => (
                Some((
                    [pos.x, pos.y, pos.z],
                    host.block_state_string(state).unwrap_or_else(|| "unknown".to_string()),
                )),
                None,
            ),
            Some(CrosshairTarget::Entity { entity, point }) => {
                let health = host.living(entity).and_then(|l| Some((l.health(host)?, l.max_health(host)?)));
                (None, Some((entity.name(host).unwrap_or_else(|| "entity".to_string()), point, health)))
            }
            // non_exhaustive enum: future variants read as no target.
            _ => (None, None),
        };
        Snapshot {
            in_world: player.is_some(),
            fps: host.client_session().client_frame_stats().map(|stats| stats.fps),
            graphics: {
                let options = host.graphics_options();
                Some((options.fov, options.brightness))
            },
            heightmaps: if loaded {
                block.map(|p| [mod_api::Heightmap::WorldSurface, mod_api::Heightmap::MotionBlocking, mod_api::Heightmap::OceanFloor].map(|kind| {
                    host.client_surface_heights(&[(p[0], p[2])], kind).ok()
                        .and_then(|heights| heights.first().copied().flatten())
                        .and_then(|height| height.checked_sub(1))
                })).unwrap_or_default()
            } else { [None; 3] },
            connection: host.client_session().client_server().map(|server| {
                (server.integrated_local, host.client_session().client_latency())
            }),
            permission_level: None,
            position,
            dimension: player.and_then(|p| p.dimension(host)).map(|d| d.to_string()),
            gamemode: player.and_then(|p| p.game_mode(host)),
            held_item: player.map(|_| host.local_held_stack(mod_api::Hand::Main).is_some_and(|stack| stack.count() > 0 && stack.item().id(host) != "minecraft:air")),
            build_height: level.and_then(|l| l.height(host)),
            clock: host.clock().map(|c| (c.game_time, c.day_time)),
            yaw_pitch: camera.as_ref().map(|c| (c.yaw, c.pitch)),
            eye_height: camera.as_ref().map(|c| c.eye_height),
            sky_light,
            block_light,
            loaded,
            biome,
            health,
            food: player.and_then(|p| p.food(host)).map(|f| (f.level, f.saturation)),
            experience: player.and_then(|p| p.experience(host)).map(|x| (x.level, x.total, x.progress)),
            effects,
            inventory,
            inventory_available,
            inventory_snbt,
            inventory_slots,
            uuid: player.map(|p| p.uuid()),
            target_block,
            target_entity,
        }
    }
}

/// Incremental loaded-block search over inclusive X/Z and exclusive Y bounds.
#[allow(dead_code)]
pub struct BlockSearch {
    id: String,
    origin: [f64; 3],
    min: [i32; 3],
    max: [i32; 3],
    next: Option<[i32; 3]>,
    nearest: Option<([i32; 3], f64)>,
}

#[allow(dead_code)]
impl BlockSearch {
    pub fn new(id: &str, origin: [f64; 3], min: [i32; 3], max_exclusive: [i32; 3]) -> Result<Self, &'static str> {
        if id.is_empty() || origin.iter().any(|v| !v.is_finite()) || (0..3).any(|i| min[i] >= max_exclusive[i]) {
            return Err("Invalid block search");
        }
        Ok(Self { id: canonical_id(id), origin, min, max: max_exclusive, next: Some(min), nearest: None })
    }

    /// Returns true once every position was visited. Unloaded positions are skipped.
    pub fn advance(&mut self, budget: usize, mut block_at: impl FnMut([i32; 3]) -> Option<String>) -> bool {
        for _ in 0..budget {
            let Some(pos) = self.next else { break };
            if block_at(pos).as_deref() == Some(self.id.as_str()) {
                let distance = distance_squared(self.origin, pos.map(|v| v as f64 + 0.5));
                if self.nearest.is_none_or(|(_, best)| distance < best) {
                    self.nearest = Some((pos, distance));
                }
            }
            let mut next = pos;
            next[0] += 1;
            if next[0] == self.max[0] {
                next[0] = self.min[0];
                next[2] += 1;
                if next[2] == self.max[2] {
                    next[2] = self.min[2];
                    next[1] += 1;
                }
            }
            self.next = (next[1] < self.max[1]).then_some(next);
        }
        self.next.is_none()
    }

    pub fn advance_host(&mut self, host: &dyn ClientHost, level: mod_api::LevelRef, budget: usize) -> bool {
        self.advance(budget, |pos| level.block(host, pos).map(|block| block.id(host)))
    }

    pub fn result(&self) -> Option<([i32; 3], f64)> {
        self.next.is_none().then_some(self.nearest).flatten()
    }
}

fn canonical_id(id: &str) -> String {
    if id.contains(':') { id.to_string() } else { format!("minecraft:{id}") }
}

fn distance_squared(a: [f64; 3], b: [f64; 3]) -> f64 {
    (0..3).map(|i| (a[i] - b[i]).powi(2)).sum()
}

/// Format a loaded raycast hit; state serialization contains the block ID and properties.
pub fn target_block_report(pos: [i32; 3], state: &str, eye: Option<[f64; 3]>) -> String {
    let (id, properties) = match state.split_once('[') {
        Some((id, properties)) if properties.ends_with(']') => {
            let mut properties: Vec<_> = properties[..properties.len() - 1].split(',').collect();
            properties.sort_unstable();
            (id, properties.join(", "))
        }
        _ => (state, "none".to_string()),
    };
    let distance = eye.map(|eye| format!("{:.2} blocks", distance_squared(eye, pos.map(|v| v as f64 + 0.5)).sqrt()))
        .unwrap_or_else(|| "unavailable".to_string());
    format!("Targeted block: {id}; block={}, {}, {}; distance to block center={distance}; properties={properties}", pos[0], pos[1], pos[2])
}

/// Nearest client-visible entities of one type inside explicit finite bounds.
#[allow(dead_code)]
pub fn find_entities(host: &dyn ClientHost, level: mod_api::LevelRef, id: &str, origin: [f64; 3], min: [f64; 3], max: [f64; 3]) -> Option<Vec<(String, [f64; 3], f64)>> {
    if id.is_empty() || origin.iter().chain(min.iter()).chain(max.iter()).any(|v| !v.is_finite()) || (0..3).any(|i| min[i] > max[i]) {
        return None;
    }
    let id = canonical_id(id);
    let mut found: Vec<_> = level.entities_in(host, min, max)?.into_iter().filter_map(|entity| {
        if entity.kind(host)?.id(host) != id { return None; }
        let pos = entity.position(host)?;
        if pos.iter().any(|v| !v.is_finite()) { return None; }
        Some((entity.name(host).unwrap_or_else(|| id.clone()), pos, distance_squared(origin, pos)))
    }).collect();
    found.sort_by(|a, b| a.2.total_cmp(&b.2));
    found.truncate(64);
    Some(found)
}

/// `BlockPos` floor of a precise position.
pub fn block_pos(p: [f64; 3]) -> [i32; 3] {
    [p[0].floor() as i32, p[1].floor() as i32, p[2].floor() as i32]
}

/// Port of commands/chunk.kt `chunkInfo` — floorDiv/floorMod, exact format.
pub fn chunk_info(x: i32, y: i32, z: i32) -> String {
    let (cx, cz) = (x.div_euclid(16), z.div_euclid(16));
    format!(
        "chunk X/Z={}, {}; sectionY={}; local block X/Y/Z={}, {}, {}; region file=r.{}.{}.mca; region-local chunk X/Z={}, {}",
        cx, cz, y.div_euclid(16),
        x.rem_euclid(16), y.rem_euclid(16), z.rem_euclid(16),
        cx.div_euclid(32), cz.div_euclid(32),
        cx.rem_euclid(32), cz.rem_euclid(32),
    )
}

/// commands/coordinates.kt: clipboard text `%.2f %.2f %.2f`.
pub fn coordinates(pos: [f64; 3]) -> String {
    format!("{:.2} {:.2} {:.2}", pos[0], pos[1], pos[2])
}

/// `Mth.wrapDegrees` to -180..180.
pub fn wrap_degrees(mut deg: f32) -> f32 {
    deg %= 360.0;
    if deg >= 180.0 {
        deg -= 360.0;
    }
    if deg < -180.0 {
        deg += 360.0;
    }
    deg
}

/// F3 cardinal: `Direction.fromYRot` — south at yaw 0, west at 90.
pub fn cardinal(yaw: f32) -> &'static str {
    let i = ((yaw as f64 * 4.0 / 360.0) + 0.5).floor() as i32;
    ["south", "west", "north", "east"][i.rem_euclid(4) as usize]
}

pub fn facing_report(yaw: f32, pitch: f32) -> String {
    format!(
        "{}; yaw={:.3}°; pitch={:.3}° (positive pitch looks down)",
        cardinal(yaw), wrap_degrees(yaw), wrap_degrees(pitch),
    )
}

/// commands/position.kt. Eye height comes from the camera; absent → eye line omitted.
pub fn position_report(pos: [f64; 3], eye_height: Option<f32>) -> String {
    let b = block_pos(pos);
    let mut out = format!(
        "XYZ={:.3}, {:.3}, {:.3}; block={}, {}, {}",
        pos[0], pos[1], pos[2], b[0], b[1], b[2],
    );
    if let Some(h) = eye_height {
        out += &format!("; eye XYZ={:.3}, {:.3}, {:.3}", pos[0], pos[1] + h as f64, pos[2]);
    }
    out
}

pub fn dimension_report(dimension: &str, min_y: i32, height: i32) -> String {
    format!(
        "{}; min Y={}; max Y={} (exclusive); height={}",
        dimension, min_y, min_y + height, height,
    )
}

pub fn world_time_report(game_time: i64, day_time: i64) -> String {
    format!(
        "day={} (zero-based); dayTime={} (overworld clock ticks); time of day={}/24000; gameTime={}",
        day_time.div_euclid(24000), day_time, day_time.rem_euclid(24000), game_time,
    )
}

pub fn moon_phase_report(day_time: i64) -> String {
    let phases = ["Full moon", "Waning gibbous", "Third quarter", "Waning crescent", "New moon", "Waxing crescent", "First quarter", "Waxing gibbous"];
    let phase = day_time.div_euclid(24000).rem_euclid(8) as usize;
    format!("{}; {} Minecraft days until next full moon", phases[phase], (8 - phase) % 8)
}

pub fn light_report(pos: [i32; 3], sky: i32, block: i32) -> String {
    format!(
        "at {}, {}, {}; sky={}; block={}; max(sky, block)={}; range 0–15, not gamma/perceived brightness",
        pos[0], pos[1], pos[2], sky, block, sky.max(block),
    )
}

pub fn biome_report(id: &str, pos: [i32; 3]) -> String {
    format!("{} at {}, {}, {}", id, pos[0], pos[1], pos[2])
}

pub fn player_info_report(health: (f32, f32, f32), food: (i32, f32), xp: (i32, i32, f32), mode: &str) -> String {
    format!(
        "health={}/{}; absorption={}; hunger={}/20; saturation={}; XP level={}, total={}, progress={:.3}%; gamemode={}",
        health.0, health.1, health.2, food.0, food.1, xp.0, xp.1, xp.2 * 100.0, mode,
    )
}

/// commands/effects.kt: sorted by id, amplifier/level, duration ticks + seconds.
pub fn effects_report(effects: &[(String, i32, i32)]) -> String {
    if effects.is_empty() {
        return "No active status effects".to_string();
    }
    let mut sorted: Vec<&(String, i32, i32)> = effects.iter().collect();
    sorted.sort_by(|a, b| a.0.cmp(&b.0));
    sorted
        .iter()
        .map(|(id, amplifier, duration)| {
            let dur = if *duration < 0 {
                "infinite".to_string()
            } else {
                format!("{} ticks ({:.3} s at 20 ticks/s)", duration, *duration as f64 / 20.0)
            };
            format!("{}; amplifier={}, level={}; duration={}", id, amplifier, *amplifier as i64 + 1, dur)
        })
        .collect::<Vec<_>>()
        .join("; ")
}

/// Standard hyphenated UUID text.
pub fn uuid_string(uuid: u128) -> String {
    let h = format!("{:032x}", uuid);
    format!("{}-{}-{}-{}-{}", &h[0..8], &h[8..12], &h[12..16], &h[16..20], &h[20..32])
}

/// commands/teleport.kt bounds: x/z ±30,000,000, y ±20,000,000 (inclusive).
/// NaN fails every range check.
// tp needs wave B LocationStore, creative_give needs the creative packet path.
#[allow(dead_code)]
pub fn tp_bounds_ok(x: f64, y: f64, z: f64) -> bool {
    (-30_000_000.0..=30_000_000.0).contains(&x)
        && (-30_000_000.0..=30_000_000.0).contains(&z)
        && (-20_000_000.0..=20_000_000.0).contains(&y)
}

/// Build-height check: min_y ≤ y < exclusive max_y.
#[allow(dead_code)]
pub fn tp_height_ok(y: f64, min_y: i32, max_y_exclusive: i32) -> bool {
    y >= min_y as f64 && y < max_y_exclusive as f64
}

/// One inventory slot for [`creative_plan`]: `count` 0 = empty; `matches` =
/// same item AND components as the incoming stack (caller decides via
/// `ItemStack::is_stackable_with`).
#[allow(dead_code)]
#[derive(Debug, Clone, Copy)]
pub struct PlanSlot {
    pub count: u32,
    pub matches: bool,
}

/// Port of commands/give.kt `creativePlan` (pure): quantity 1..=2304, two
/// passes (matching non-empty stacks first, then empty slots), per-slot limit
/// `min(maxStackSize, slotLimit)` passed as one `limit`. Returns
/// `(slot, new_count)` changes; errors verbatim.
/// container slot limits ever differ.
#[allow(dead_code)]
pub fn creative_plan(slots: &[PlanSlot], quantity: u32, limit: u32) -> Result<Vec<(usize, u32)>, String> {
    if !(1..=2304).contains(&quantity) {
        return Err("Quantity must be between 1 and 2304".to_string());
    }
    let mut remaining = quantity;
    let mut changes = Vec::new();
    for empty_pass in [false, true] {
        for (slot, s) in slots.iter().enumerate() {
            if remaining == 0 {
                break;
            }
            if (s.count == 0) != empty_pass || (!empty_pass && !s.matches) {
                continue;
            }
            let added = remaining.min(limit.saturating_sub(s.count));
            if added > 0 {
                changes.push((slot, s.count + added));
                remaining -= added;
            }
        }
    }
    if remaining > 0 {
        return Err(format!("Not enough inventory space for {} items", quantity));
    }
    Ok(changes)
}

#[cfg(test)]
mod tests {
    struct MenuHost;
    impl mod_api::Host for MenuHost {}
    mod_api::impl_host_areas!(MenuHost);
    impl mod_api::ClientHost for MenuHost {}
    mod_api::impl_client_host_areas!(MenuHost, except(menus));
    impl mod_api::prelude::MenusClientHost for MenuHost {
        fn local_player(&self) -> Option<mod_api::PlayerRef> { None }
    }

    #[test]
    fn menu_snapshot_skips_world_reads() {
        let snapshot = Snapshot::read(&MenuHost);
        assert!(!snapshot.in_world);
        assert!(!snapshot.loaded);
        assert!(!snapshot.inventory_available);
        assert!(snapshot.fps.is_none());
        assert!(snapshot.graphics.is_none());
        assert_eq!(snapshot.heightmaps, [None; 3]);
        assert!(snapshot.connection.is_none());
        assert!(snapshot.permission_level.is_none());
        assert!(snapshot.gamemode.is_none());
        assert!(snapshot.dimension.is_none());
        assert!(snapshot.position.is_none());
        assert!(snapshot.clock.is_none());
        assert!(snapshot.yaw_pitch.is_none());
        assert!(snapshot.inventory.is_empty());
        assert!(snapshot.inventory_slots.is_none());
        assert!(snapshot.target_block.is_none());
        assert!(snapshot.target_entity.is_none());
    }

    #[test]
    fn inventory_slots_preserve_positions_and_failures() {
        use super::{serialize_inventory, InventorySlot};
        assert_eq!(serialize_inventory::<u8>(None, |_| unreachable!()), None);
        assert_eq!(serialize_inventory(Some(vec![] as Vec<Option<u8>>), |_| unreachable!()), Some(vec![]));
        assert_eq!(
            serialize_inventory(Some(vec![None, Some(1), Some(2), None]), |item| {
                (*item == 1).then(|| "stack".to_string())
            }),
            Some(vec![InventorySlot::Empty, InventorySlot::Serialized("stack".to_string()), InventorySlot::SerializationFailed, InventorySlot::Empty])
        );
    }
    use super::*;

    #[test]
    fn target_block_details() {
        assert_eq!(target_block_report([1, 2, 3], "minecraft:stairs[waterlogged=false,facing=east]", Some([1.5, 2.5, 1.5])), "Targeted block: minecraft:stairs; block=1, 2, 3; distance to block center=2.00 blocks; properties=facing=east, waterlogged=false");
        assert_eq!(target_block_report([0, 0, 0], "minecraft:stone", None), "Targeted block: minecraft:stone; block=0, 0, 0; distance to block center=unavailable; properties=none");
    }

    #[test]
    fn moon_phase_boundaries() {
        let phases = ["Full moon", "Waning gibbous", "Third quarter", "Waning crescent", "New moon", "Waxing crescent", "First quarter", "Waxing gibbous"];
        for (day, phase) in phases.iter().enumerate() {
            assert_eq!(moon_phase_report(day as i64 * 24000), format!("{}; {} Minecraft days until next full moon", phase, (8 - day) % 8));
        }
        assert_eq!(moon_phase_report(-1), "Waxing gibbous; 1 Minecraft days until next full moon");
        assert_eq!(moon_phase_report(8 * 24000), "Full moon; 0 Minecraft days until next full moon");
        assert!(!moon_phase_report(i64::MIN).is_empty());
    }

    #[test]
    fn block_search_budget_bounds_and_nearest() {
        let mut search = BlockSearch::new("stone", [0.0, 0.0, 0.0], [-1, 0, 0], [2, 1, 1]).unwrap();
        assert!(!search.advance(0, |_| panic!("zero budget")));
        assert!(!search.advance(2, |p| (p[0] == -1 || p[0] == 0).then(|| "minecraft:stone".to_string())));
        assert_eq!(search.result(), None);
        assert!(search.advance(1, |_| None));
        assert_eq!(search.result(), Some(([-1, 0, 0], 0.75)));
        assert!(BlockSearch::new("stone", [f64::NAN, 0.0, 0.0], [0; 3], [1; 3]).is_err());
        assert!(BlockSearch::new("", [0.0; 3], [0; 3], [1; 3]).is_err());
        assert!(BlockSearch::new("stone", [0.0; 3], [0; 3], [0; 3]).is_err());
        assert_eq!(canonical_id("mod:stone"), "mod:stone");
    }

    #[test]
    fn chunk_info_negative_coords() {
        assert_eq!(
            chunk_info(-1, -1, -1),
            "chunk X/Z=-1, -1; sectionY=-1; local block X/Y/Z=15, 15, 15; region file=r.-1.-1.mca; region-local chunk X/Z=31, 31"
        );
        assert_eq!(
            chunk_info(0, 64, 0),
            "chunk X/Z=0, 0; sectionY=4; local block X/Y/Z=0, 0, 0; region file=r.0.0.mca; region-local chunk X/Z=0, 0"
        );
        assert_eq!(block_pos([-0.5, 63.9, 16.0]), [-1, 63, 16]);
    }

    #[test]
    fn formats() {
        assert_eq!(coordinates([1.005, -2.5, 3.0]), "1.00 -2.50 3.00");
        assert_eq!(
            world_time_report(100, 25000),
            "day=1 (zero-based); dayTime=25000 (overworld clock ticks); time of day=1000/24000; gameTime=100"
        );
        assert!(world_time_report(0, -1).contains("day=-1"));
        assert_eq!(dimension_report("minecraft:overworld", -64, 384), "minecraft:overworld; min Y=-64; max Y=320 (exclusive); height=384");
        assert_eq!(uuid_string(0), "00000000-0000-0000-0000-000000000000");
        assert_eq!(uuid_string(u128::MAX), "ffffffff-ffff-ffff-ffff-ffffffffffff");
    }

    #[test]
    fn facing_cardinal_and_wrap() {
        assert_eq!(cardinal(0.0), "south");
        assert_eq!(cardinal(90.0), "west");
        assert_eq!(cardinal(180.0), "north");
        assert_eq!(cardinal(-90.0), "east");
        assert_eq!(cardinal(45.0), "west"); // fromYRot rounds to nearest cardinal
        assert_eq!(wrap_degrees(190.0), -170.0);
        assert_eq!(wrap_degrees(-190.0), 170.0);
        assert_eq!(wrap_degrees(360.0), 0.0);
        assert!(facing_report(0.0, 10.0).starts_with("south; yaw=0.000°; pitch=10.000°"));
    }

    #[test]
    fn effects_sorted_and_infinite() {
        assert_eq!(effects_report(&[]), "No active status effects");
        let e = vec![
            ("minecraft:speed".to_string(), 1, 200),
            ("minecraft:absorption".to_string(), 0, -1),
        ];
        let r = effects_report(&e);
        assert!(r.starts_with("minecraft:absorption; amplifier=0, level=1; duration=infinite"));
        assert!(r.contains("minecraft:speed; amplifier=1, level=2; duration=200 ticks (10.000 s at 20 ticks/s)"));
    }

    #[test]
    fn tp_validation() {
        assert!(tp_bounds_ok(30_000_000.0, 20_000_000.0, -30_000_000.0));
        assert!(!tp_bounds_ok(30_000_001.0, 0.0, 0.0));
        assert!(!tp_bounds_ok(0.0, 20_000_001.0, 0.0));
        assert!(!tp_bounds_ok(f64::NAN, 0.0, 0.0));
        assert!(tp_height_ok(-64.0, -64, 320));
        assert!(!tp_height_ok(320.0, -64, 320)); // exclusive max
        assert!(!tp_height_ok(-65.0, -64, 320));
    }

    #[test]
    fn creative_plan_merges_before_empty() {
        let slots = [
            PlanSlot { count: 0, matches: false },        // 0 empty
            PlanSlot { count: 60, matches: true },        // 1 matching, room 4
            PlanSlot { count: 64, matches: true },        // 2 full
            PlanSlot { count: 10, matches: false },       // 3 other item
        ];
        // 8 items: 4 into slot 1, then 4 into empty slot 0.
        assert_eq!(creative_plan(&slots, 8, 64).unwrap(), vec![(1, 64), (0, 4)]);
        // Exact fill of matching stack only.
        assert_eq!(creative_plan(&slots, 4, 64).unwrap(), vec![(1, 64)]);
        // Not enough space: 4 + 64 = 68 < 69.
        assert_eq!(creative_plan(&slots, 69, 64).unwrap_err(), "Not enough inventory space for 69 items");
        // Slot limit caps merges and empties alike.
        assert_eq!(creative_plan(&slots, 20, 16).unwrap_err(), "Not enough inventory space for 20 items");
    }

    #[test]
    fn creative_plan_quantity_bounds() {
        let slots = [PlanSlot { count: 0, matches: false }; 36];
        assert_eq!(creative_plan(&slots, 0, 64).unwrap_err(), "Quantity must be between 1 and 2304");
        assert_eq!(creative_plan(&slots, 2305, 64).unwrap_err(), "Quantity must be between 1 and 2304");
        assert_eq!(creative_plan(&slots, 2304, 64).unwrap().len(), 36);
    }
}
