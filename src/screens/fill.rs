//! Fill screen — ui/FillScreen.kt + platform/RegionSelectionState.kt port.
//!
//! DEVIATION: coordinate text inputs replace Kotlin's LMB/RMB world selection
//! (the screen contract has no raycast/input-hook route). The RegionSelectionState
//! security semantics are preserved fail-closed: world/height bounds, checked
//! volume math and the 32768-block cap. The command goes out as
//! `ScreenAction::Send`; the server re-checks permissions, chunks and its own
//! volume limit.
//!
//! "server advertised" check is dropped; the server rejects absent commands.
//! Free-text block IDs retain the coordinate workflow; sync_host refreshes registry previews.

use crate::permissions::{self, Access};
use crate::world;

use super::{button, button_row, draw_panel, error_line, fit, in_rect, panel_rect, screen_bg, title, ScreenAction, ACCENT, BTN, MUTED, TEXT};

use mod_api::HostBlockStates;

/// Kotlin BlockIcon: authoritative mineable tags, then first correct tool, never name heuristics.
pub(crate) fn block_icon(host: &dyn mod_api::ClientHost, id: &str) -> (Option<mod_api::ItemStack>, Option<mod_api::ItemStack>) {
    let Some(block) = host.block_key(id.trim()) else { return (None, None) };
    let item = host.block_item(block).filter(|key| key.id(host) != "minecraft:air")
        .and_then(|key| mod_api::ItemStack::new(key, 1));
    let tool = host.block_state_default(block).and_then(|state| {
        let kind = ["pickaxe", "axe", "shovel", "hoe"].into_iter()
            .find(|kind| host.block_in_tag(block, &format!("minecraft:mineable/{kind}")) == Some(true))?;
        ["wooden", "stone", "copper", "iron", "diamond", "netherite"].into_iter().find_map(|tier| {
            let id = mod_api::Identifier::parse(&format!("minecraft:{tier}_{kind}")).ok()?;
            let stack = mod_api::ItemStack::new(host.item_key(&id)?, 1)?;
            (host.block_states().is_correct_tool_for_drops(state, &stack) == Some(true)).then_some(stack)
        })
    });
    (item, tool)
}

pub(crate) fn material_count(a: [i32; 3], b: [i32; 3], stack: u32, shell: bool) -> Option<(i64, i64, i64, i64)> {
    if !(1..=99).contains(&stack) { return None; }
    let lengths: Vec<_> = (0..3).map(|i| (i64::from(a[i]) - i64::from(b[i])).abs() + 1).collect();
    let volume = lengths.iter().try_fold(1i64, |n, &v| n.checked_mul(v))?;
    let interior = if shell { lengths.iter().try_fold(1i64, |n, &v| n.checked_mul((v - 2).max(0)))? } else { 0 };
    let blocks = volume - interior;
    let stack = i64::from(stack);
    Some((blocks, blocks / stack, blocks % stack, (blocks / (27 * stack)) + i64::from(blocks % (27 * stack) != 0)))
}

pub(crate) const MAX_VOLUME: i64 = 32768;
pub(crate) const FILL_MODES: [&str; 5] = ["replace", "destroy", "keep", "hollow", "outline"];

/// Kotlin `fillModeHelp`.
pub(crate) fn fill_mode_help(mode: &str) -> &'static str {
    match mode {
        "destroy" => "Break existing blocks and drop their items.",
        "keep" => "Fill air only; preserve existing blocks.",
        "hollow" => "Fill boundary; clear interior to air.",
        "outline" => "Fill boundary; preserve interior.",
        _ => "Replace all blocks in region.",
    }
}

/// Block coordinate input: optional leading '-', ASCII digits, i32 range.
pub(crate) fn parse_coord(text: &str) -> Option<i32> {
    let t = text.trim();
    let digits = t.strip_prefix('-').unwrap_or(t);
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    t.parse().ok()
}

pub(crate) fn bounds(a: [i32; 3], b: [i32; 3]) -> ([i32; 3], [i32; 3]) {
    let mut lo = [0; 3];
    let mut hi = [0; 3];
    for i in 0..3 {
        lo[i] = a[i].min(b[i]);
        hi[i] = a[i].max(b[i]);
    }
    (lo, hi)
}

/// RegionSelectionState.volume(): checked multiply (Math.multiplyExact);
/// overflow → None → fail-closed.
pub(crate) fn volume(a: [i32; 3], b: [i32; 3]) -> Option<i64> {
    let (lo, hi) = bounds(a, b);
    let mut v: i64 = 1;
    for i in 0..3 {
        v = v.checked_mul(hi[i] as i64 - lo[i] as i64 + 1)?;
    }
    Some(v)
}

/// Kotlin `valid(p)`: x/z ±29,999,999, y within the inclusive build height.
pub(crate) fn coord_ok(p: [i32; 3], min_y: i32, max_y: i32) -> bool {
    (p[0] as i64).abs() <= 29_999_999
        && (p[2] as i64).abs() <= 29_999_999
        && p[1] >= min_y
        && p[1] <= max_y
}

/// Shared source validation → normalized "x1 y1 z1 x2 y2 z2". Errors verbatim
/// from RegionSelectionState.command().
pub(crate) fn source_coords(a: [i32; 3], b: [i32; 3], min_y: i32, max_y: i32) -> Result<String, String> {
    let (lo, hi) = bounds(a, b);
    if !coord_ok(lo, min_y, max_y) || !coord_ok(hi, min_y, max_y) {
        return Err("Source outside build height or world coordinates".into());
    }
    match volume(a, b) {
        Some(v) if v <= MAX_VOLUME => {}
        _ => return Err("Region too large; max 32768 blocks".into()),
    }
    Ok(format!("{} {} {} {} {} {}", lo[0], lo[1], lo[2], hi[0], hi[1], hi[2]))
}

/// Identifier grammar `[a-z0-9_.-]+:[a-z0-9/._-]+` — shared with dimensions.
pub(crate) fn valid_block_id(s: &str) -> bool {
    super::locations::valid_dimension(s)
}

const PANEL_W: f32 = 520.0;
const PANEL_H: f32 = 224.0;
/// Controls: 0..2 from xyz, 3..5 to xyz, 6 block, 7 replace filter,
/// 8 mode cycle, 9 any-block, 10 back, 11 fill.
const CONTROLS: usize = 12;

pub struct FillScreen {
    in_world: bool,
    permission_level: Option<u8>,
    gamemode: Option<mod_api::GameMode>,
    build_height: Option<(i32, i32)>,
    values: [String; 8],
    field: usize,
    mode_idx: usize,
    error: Option<String>,
    icons: [(Option<mod_api::ItemStack>, Option<mod_api::ItemStack>); 2],
    stack_size: Option<u32>,
}

impl FillScreen {
    pub fn new(snap: &world::Snapshot) -> Self {
        let corner = snap
            .target_block
            .as_ref()
            .map(|(p, _)| *p)
            .or_else(|| snap.position.map(world::block_pos));
        let mut values: [String; 8] = Default::default();
        if let Some(p) = corner {
            for i in 0..3 {
                values[i] = p[i].to_string();
                values[3 + i] = p[i].to_string();
            }
        }
        FillScreen {
            in_world: snap.in_world,
            permission_level: snap.permission_level,
            gamemode: snap.gamemode,
            build_height: snap.build_height,
            values,
            field: 6,
            mode_idx: 0,
            error: None,
            icons: Default::default(),
            stack_size: None,
        }
    }

    /// Call after input and registry refresh; previews are read-only, never mutate inventory.
    pub fn sync_host(&mut self, host: &dyn mod_api::ClientHost) {
        self.icons = [block_icon(host, &self.values[6]), block_icon(host, &self.values[7])];
        self.stack_size = self.icons[0].0.as_ref().and_then(|s| host.max_stack_size(s.item())).filter(|n| (1..=99).contains(n));
    }

    fn mode(&self) -> &'static str {
        FILL_MODES[self.mode_idx]
    }

    fn fail(&mut self, msg: &str) -> ScreenAction {
        self.error = Some(msg.to_string());
        ScreenAction::None
    }

    fn gate(&self) -> Option<String> {
        let ctx = permissions::Ctx {
            in_menu: !self.in_world,
            permission_granted: permissions::permission_granted(2, self.permission_level),
            gamemode: self.gamemode,
        };
        permissions::access_reason(Access::OP2, &ctx)
            .or_else(|| permissions::world_unavailable(true, self.in_world).map(str::to_string))
    }

    fn corners(&self) -> Result<([i32; 3], [i32; 3]), String> {
        let mut a = [0; 3];
        let mut b = [0; 3];
        for i in 0..3 {
            a[i] = parse_coord(&self.values[i]).ok_or("Enter all six source coordinates")?;
            b[i] = parse_coord(&self.values[3 + i]).ok_or("Enter all six source coordinates")?;
        }
        Ok((a, b))
    }

    fn submit(&mut self) -> ScreenAction {
        if let Some(reason) = self.gate() {
            self.error = Some(reason.clone());
            return ScreenAction::Toast(reason);
        }
        let Some((min_y, height)) = self.build_height else {
            return self.fail("World height unavailable; join a world first");
        };
        let Some(max_y) = height.checked_sub(1).filter(|_| height > 0).and_then(|offset| min_y.checked_add(offset)) else {
            return self.fail("Invalid world build height");
        };
        let block = self.values[6].trim();
        if block.is_empty() {
            return self.fail("Choose a matching fill block first");
        }
        if !valid_block_id(block) {
            return self.fail("Invalid block ID");
        }
        let mode = self.mode();
        let replace = self.values[7].trim();
        if !replace.is_empty() {
            if mode != "replace" {
                return self.fail("Block filter requires fill replace mode");
            }
            if !valid_block_id(replace) {
                return self.fail("Invalid replacement block ID");
            }
        }
        let (a, b) = match self.corners() {
            Ok(c) => c,
            Err(e) => return self.fail(&e),
        };
        // Kotlin passes level.maxY (inclusive top buildable block).
        let coords = match source_coords(a, b, min_y, max_y) {
            Ok(c) => c,
            Err(e) => return self.fail(&e),
        };
        let mut cmd = format!("/fill {coords} {block} {mode}");
        if !replace.is_empty() {
            cmd.push(' ');
            cmd.push_str(replace);
        }
        self.error = None;
        ScreenAction::Send(cmd)
    }

    fn cycle_mode(&mut self) -> ScreenAction {
        let next = (self.mode_idx + 1) % FILL_MODES.len();
        if !self.values[7].trim().is_empty() && FILL_MODES[next] != "replace" {
            return self.fail("Clear Replace only with Any block before changing mode");
        }
        self.mode_idx = next;
        self.error = None;
        ScreenAction::None
    }

    fn activate(&mut self, control: usize) -> ScreenAction {
        match control {
            8 => self.cycle_mode(),
            9 => {
                self.values[7].clear();
                self.error = None;
                ScreenAction::None
            }
            10 => ScreenAction::Back,
            11 => self.submit(),
            _ => {
                self.field = (control + 1).min(7);
                ScreenAction::None
            }
        }
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let ctrl = modifiers & (2 | 8) != 0 && modifiers & 4 == 0;
        let shift = modifiers & 1 != 0;
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if ctrl => self.submit(),
            "key.keyboard.tab" | "key.keyboard.down" | "key.keyboard.up" => {
                let back = key == "key.keyboard.up" || shift;
                self.field = if back {
                    (self.field + CONTROLS - 1) % CONTROLS
                } else {
                    (self.field + 1) % CONTROLS
                };
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => self.activate(self.field),
            "key.keyboard.backspace" => {
                if self.field < 8 {
                    self.values[self.field].pop();
                }
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    pub fn ch(&mut self, c: char) {
        if self.field >= 8 || c.is_control() {
            return;
        }
        let v = &mut self.values[self.field];
        if self.field < 6 {
            if (c.is_ascii_digit() || c == '-') && v.len() < 11 {
                v.push(c);
            }
        } else if (c.is_ascii_lowercase() || c.is_ascii_digit() || "_.-:/".contains(c)) && v.encode_utf16().count() < 128 {
            v.push(c);
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = panel_rect(size, PANEL_W, PANEL_H);
        for row in 0..4 {
            if row < 2 {
                for i in 0..3 {
                    if in_rect(mouse, coord_field(panel, row, i)) {
                        self.field = row * 3 + i;
                        return ScreenAction::None;
                    }
                }
            } else if in_rect(mouse, wide_field(panel, row)) {
                self.field = 4 + row; // row 2 → block(6), row 3 → replace(7)
                return ScreenAction::None;
            }
        }
        let (mode_r, any_r) = mode_buttons(panel);
        if in_rect(mouse, mode_r) {
            self.field = 8;
            return self.cycle_mode();
        }
        if in_rect(mouse, any_r) {
            self.field = 9;
            return self.activate(9);
        }
        let (back, fill) = bottom_buttons(panel);
        if in_rect(mouse, back) {
            return ScreenAction::Back;
        }
        if in_rect(mouse, fill) {
            self.field = 11;
            return self.submit();
        }
        ScreenAction::None
    }

    pub fn scroll(&mut self, delta: f64) {
        self.field = if delta > 0.0 {
            (self.field + CONTROLS - 1) % CONTROLS
        } else {
            (self.field + 1) % CONTROLS
        };
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = panel_rect(size, PANEL_W, PANEL_H);
        draw_panel(d, panel);
        title(d, panel, "Fill region");
        for (row, label) in ["From", "To", "Block", "Replace only"].iter().enumerate() {
            let y = panel[1] + 26.0 + row as f32 * 28.0;
            d.text(label, [panel[0] + 8.0, y + 6.0], TEXT, false);
            if row < 2 {
                for i in 0..3 {
                    self.draw_field(d, coord_field(panel, row, i), row * 3 + i, now_ms);
                }
            } else {
                self.draw_field(d, wide_field(panel, row), 4 + row, now_ms);
            }
        }
        let (mode_r, any_r) = mode_buttons(panel);
        button(d, mode_r, &format!("Mode: {}", self.mode()), mouse, self.field == 8, true);
        button(d, any_r, "Any block", mouse, self.field == 9, !self.values[7].trim().is_empty());
        let help = if self.mode() == "replace" {
            format!("Replace only: {} · Any block clears filter", if self.values[7].trim().is_empty() { "Any block".to_string() } else { self.values[7].trim().to_string() })
        } else {
            fill_mode_help(self.mode()).to_string()
        };
        let help = fit(d, &help, panel[2] - 16.0);
        d.text(&help, [panel[0] + 8.0, panel[1] + 164.0], MUTED, false);
        let materials = self.corners().ok().and_then(|(a, b)| self.stack_size.and_then(|stack| material_count(a, b, stack, matches!(self.mode(), "hollow" | "outline"))));
        let hint = materials.map(|(blocks, stacks, remainder, boxes)| format!("{blocks} placed; {stacks} stacks + {remainder}; {boxes} shulkers; consumes none{}", if self.mode() == "keep" || !self.values[7].trim().is_empty() { "; upper bound" } else { "" }))
            .unwrap_or_else(|| "Material estimate unavailable; block/stack metadata required".into());
        d.text(&fit(d, &hint, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 178.0], MUTED, false);
        for (i, (block, tool)) in self.icons.iter().enumerate() {
            let x = panel[0] + panel[2] - 30.0;
            let y = panel[1] + 84.0 + i as f32 * 28.0;
            if let Some(stack) = block { d.item_stack(stack, [x, y], 16.0); }
            if let Some(stack) = tool { d.item_stack(stack, [x + 8.0, y + 8.0], 8.0); }
        }
        let (back, fill) = bottom_buttons(panel);
        button(d, back, "Back", mouse, self.field == 10, true);
        button(d, fill, "Fill", mouse, self.field == 11, true);
        if let Some(e) = &self.error {
            error_line(d, size, e);
        }
    }

    fn draw_field(&self, d: &mut dyn mod_api::DrawContext, r: [f32; 4], idx: usize, now_ms: u64) {
        d.fill(r, BTN);
        let focused = self.field == idx;
        if focused {
            d.fill([r[0], r[1], r[2], 1.0], ACCENT);
            d.fill([r[0], r[1] + r[3] - 1.0, r[2], 1.0], ACCENT);
        }
        let shown = fit(d, &self.values[idx], r[2] - if idx >= 6 { 32.0 } else { 10.0 });
        d.text(&shown, [r[0] + 5.0, r[1] + 6.0], TEXT, false);
        if focused && now_ms / 500 % 2 == 0 {
            let cx = r[0] + 5.0 + d.text_width(&shown);
            d.fill([cx, r[1] + 4.0, 1.0, 12.0], TEXT);
        }
    }
}

// --- layout (shared by click and draw) ---------------------------------------

fn coord_row(panel: [f32; 4], row: usize) -> [f32; 4] {
    [panel[0] + 90.0, panel[1] + 26.0 + row as f32 * 28.0, panel[2] - 102.0, 20.0]
}

fn coord_field(panel: [f32; 4], row: usize, i: usize) -> [f32; 4] {
    button_row(coord_row(panel, row), 3, i)
}

fn wide_field(panel: [f32; 4], row: usize) -> [f32; 4] {
    coord_row(panel, row)
}

fn mode_buttons(panel: [f32; 4]) -> ([f32; 4], [f32; 4]) {
    let r = [panel[0] + 8.0, panel[1] + 138.0, panel[2] - 16.0, 20.0];
    let third = button_row(r, 3, 0);
    ([r[0], r[1], third[2] * 2.0 + 2.0, r[3]], button_row(r, 3, 2))
}

fn bottom_buttons(panel: [f32; 4]) -> ([f32; 4], [f32; 4]) {
    let r = [panel[0] + 8.0, panel[1] + 196.0, panel[2] - 16.0, 20.0];
    let back = button_row(r, 3, 0);
    (back, [back[0] + back[2] + 2.0, r[1], r[2] - back[2] - 2.0, r[3]])
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn snap() -> world::Snapshot {
        world::Snapshot {
            in_world: true,
            permission_level: Some(2),
            build_height: Some((-64, 384)),
            target_block: Some(([1, 64, 1], "stone".into())),
            ..Default::default()
        }
    }

    fn screen() -> FillScreen {
        let mut s = FillScreen::new(&snap());
        s.values[6] = "minecraft:stone".into();
        s
    }

    struct UnknownHost;
    impl mod_api::Host for UnknownHost {}
    impl mod_api::prelude::KeysHost for UnknownHost {
        fn block_key(&self, _: &str) -> Option<mod_api::BlockKey> { None }
    }
    mod_api::impl_host_areas!(UnknownHost, except(keys));
    impl mod_api::ClientHost for UnknownHost {}
    mod_api::impl_client_host_areas!(UnknownHost);

    #[test]
    fn unknown_metadata_and_region_materials() {
        let mut s = screen();
        s.values[6] = "mod:unknown".into();
        s.sync_host(&UnknownHost);
        assert!(s.icons.iter().all(|(block, tool)| block.is_none() && tool.is_none()));
        assert_eq!(s.stack_size, None);
        assert_eq!(material_count([0; 3], [2; 3], 16, true), Some((26, 1, 10, 1)));
        assert_eq!(material_count([2; 3], [0; 3], 16, false), Some((27, 1, 11, 1)));
        assert_eq!(material_count([0; 3], [0, 2, 2], 64, true), Some((9, 0, 9, 1)));
        assert_eq!(material_count([0; 3], [26, 7, 7], 64, false), Some((1728, 27, 0, 1)));
        assert_eq!(material_count([0; 3], [1; 3], 0, false), None);
        assert_eq!(material_count([i32::MIN; 3], [i32::MAX; 3], 64, false), None);
    }

    #[test]
    fn coord_parse_strict() {
        assert_eq!(parse_coord("12"), Some(12));
        assert_eq!(parse_coord("-7"), Some(-7));
        assert_eq!(parse_coord(" 3 "), Some(3));
        assert_eq!(parse_coord(""), None);
        assert_eq!(parse_coord("+3"), None);
        assert_eq!(parse_coord("1.5"), None);
        assert_eq!(parse_coord("99999999999"), None);
        assert_eq!(parse_coord("1e3"), None);
    }

    #[test]
    fn volume_cap_and_overflow_fail_closed() {
        let a = [0, 0, 0];
        assert_eq!(volume(a, [31, 31, 31]), Some(32768));
        assert!(source_coords(a, [31, 31, 31], -64, 319).is_ok());
        assert_eq!(
            source_coords(a, [32768, 0, 0], -64, 319).unwrap_err(),
            "Region too large; max 32768 blocks"
        );
        // i32 span overflows i64 only past ~2^21 per axis; checked mul catches it.
        assert_eq!(volume([i32::MIN, 0, 0], [i32::MAX, 0, 0]), Some(4294967296));
        assert!(volume([i32::MIN, i32::MIN, 0], [i32::MAX, i32::MAX, 0]).is_none());
        assert!(source_coords([i32::MIN, i32::MIN, 0], [i32::MAX, i32::MAX, 0], -64, 319).is_err());
    }

    #[test]
    fn bounds_and_world_limits() {
        let (lo, hi) = bounds([5, 0, -2], [-1, 9, 3]);
        assert_eq!(lo, [-1, 0, -2]);
        assert_eq!(hi, [5, 9, 3]);
        assert!(coord_ok([29_999_999, 319, -29_999_999], -64, 319));
        assert!(!coord_ok([30_000_000, 0, 0], -64, 319));
        assert!(!coord_ok([0, 320, 0], -64, 319)); // exclusive top
        assert!(!coord_ok([0, -65, 0], -64, 319));
        assert_eq!(
            source_coords([0, 320, 0], [1, 320, 1], -64, 319).unwrap_err(),
            "Source outside build height or world coordinates"
        );
    }

    #[test]
    fn submit_sends_normalized_command() {
        let mut s = screen();
        s.values[0] = "5".into();
        s.values[1] = "70".into();
        s.values[2] = "5".into();
        s.values[3] = "1".into();
        s.values[4] = "64".into();
        s.values[5] = "1".into();
        assert_eq!(
            s.submit(),
            ScreenAction::Send("/fill 1 64 1 5 70 5 minecraft:stone replace".into())
        );
        s.values[7] = "minecraft:dirt".into();
        assert_eq!(
            s.submit(),
            ScreenAction::Send("/fill 1 64 1 5 70 5 minecraft:stone replace minecraft:dirt".into())
        );
    }

    #[test]
    fn gates_fail_closed() {
        let mut s = FillScreen::new(&world::Snapshot::default());
        assert_eq!(s.submit(), ScreenAction::Toast("Only available in a world".into()));
        let mut s = FillScreen::new(&world::Snapshot { in_world: true, ..Default::default() });
        assert_eq!(s.submit(), ScreenAction::Toast("Requires permission level 2".into()));
        let mut s = screen();
        s.build_height = None;
        assert!(matches!(s.submit(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("World height unavailable; join a world first"));
    }

    #[test]
    fn block_and_filter_validation() {
        let mut s = screen();
        s.values[6] = "Stone".into();
        assert!(matches!(s.submit(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Invalid block ID"));
        s.values[6] = "minecraft:stone".into();
        s.values[7] = "minecraft:dirt".into();
        s.mode_idx = 1; // destroy
        assert!(matches!(s.submit(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Block filter requires fill replace mode"));
        // Mode cycle refuses while a filter is set.
        s.mode_idx = 0;
        assert!(matches!(s.cycle_mode(), ScreenAction::None));
        assert_eq!(s.mode_idx, 0);
        assert_eq!(s.error.as_deref(), Some("Clear Replace only with Any block before changing mode"));
        s.activate(9); // Any block
        assert!(s.values[7].is_empty());
        s.cycle_mode();
        assert_eq!(s.mode(), "destroy");
    }

    #[test]
    fn missing_coords_and_cap_reject() {
        let mut s = screen();
        s.values[0].clear();
        assert!(matches!(s.submit(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Enter all six source coordinates"));
        let mut s = screen();
        s.values[0] = "0".into();
        s.values[1] = "0".into();
        s.values[2] = "0".into();
        s.values[3] = "32768".into();
        s.values[4] = "0".into();
        s.values[5] = "0".into();
        assert!(matches!(s.submit(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Region too large; max 32768 blocks"));
    }

    #[test]
    fn input_and_navigation() {
        let mut s = screen();
        s.field = 0;
        s.values[0].clear();
        s.ch('1');
        s.ch('2');
        s.ch('x'); // rejected in coord fields
        assert_eq!(s.values[0], "12");
        s.key("key.keyboard.backspace", 0);
        assert_eq!(s.values[0], "1");
        s.field = 6;
        s.values[6].clear();
        for c in "minecraft:stone".chars() {
            s.ch(c);
        }
        assert_eq!(s.values[6], "minecraft:stone");
        s.ch('A'); // uppercase rejected
        assert_eq!(s.values[6], "minecraft:stone");
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::Send("/fill 1 64 1 1 64 1 minecraft:stone replace".into()));
    }

    #[test]
    fn click_and_draw_smoke() {
        let mut s = screen();
        let panel = panel_rect(SIZE, PANEL_W, PANEL_H);
        let (mode_r, _) = mode_buttons(panel);
        s.click([mode_r[0] + 2.0, mode_r[1] + 2.0], SIZE);
        assert_eq!(s.mode(), "destroy");
        let (_, fill) = bottom_buttons(panel);
        let action = s.click([fill[0] + 2.0, fill[1] + 2.0], SIZE);
        assert!(matches!(action, ScreenAction::Send(_)));
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Fill region"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "Mode: destroy"));
        assert_eq!(d.clip_depth, 0);
    }
}
