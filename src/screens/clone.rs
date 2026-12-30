//! Clone screen — ui/CloneScreen.kt + platform/RegionSelectionState.kt port.
//!
//! DEVIATION: coordinate text inputs replace Kotlin's LMB/RMB/destination world
//! selection (no raycast route in the screen contract). Source and destination
//! bounds, checked math and the 32768-block cap stay fail-closed; the command
//! goes out as `ScreenAction::Send` for the server to re-check.
//!
//! dropped (server rejects absent commands). Gizmo preview needs world render
//! hooks → omitted (features-core §11 deviation).

use crate::permissions::{self, Access};
use crate::world;

use super::fill::{bounds, coord_ok, material_count, parse_coord, source_coords};
use super::{button, button_row, draw_panel, error_line, fit, in_rect, panel_rect, screen_bg, title, ScreenAction, ACCENT, BTN, MUTED, TEXT};

const MASKS: [&str; 2] = ["replace", "masked"];
const MODES: [&str; 3] = ["normal", "force", "move"];

fn mask_help(mask: &str) -> &'static str {
    if mask == "masked" { "Copy non-air blocks only." } else { "Copy all blocks, including air." }
}

fn mode_help(mode: &str) -> &'static str {
    match mode {
        "force" => "Allow source and destination overlap.",
        "move" => "Move blocks; clear source to air.",
        _ => "Copy blocks; reject overlapping regions.",
    }
}

const PANEL_W: f32 = 520.0;
const PANEL_H: f32 = 240.0;
/// Controls: 0..2 from, 3..5 to, 6..8 destination, 9 mask, 10 behavior,
/// 11 back, 12 clone.
const CONTROLS: usize = 13;

pub struct CloneScreen {
    in_world: bool,
    permission_level: Option<u8>,
    gamemode: Option<mod_api::GameMode>,
    build_height: Option<(i32, i32)>,
    values: [String; 9],
    field: usize,
    mask_idx: usize,
    mode_idx: usize,
    error: Option<String>,
}

impl CloneScreen {
    pub fn new(snap: &world::Snapshot) -> Self {
        let corner = snap
            .target_block
            .as_ref()
            .map(|(p, _)| *p)
            .or_else(|| snap.position.map(world::block_pos));
        let mut values: [String; 9] = Default::default();
        if let Some(p) = corner {
            for i in 0..3 {
                values[i] = p[i].to_string();
                values[3 + i] = p[i].to_string();
            }
        }
        if let Some(p) = snap.position.map(world::block_pos) {
            for i in 0..3 {
                values[6 + i] = p[i].to_string();
            }
        }
        CloneScreen {
            in_world: snap.in_world,
            permission_level: snap.permission_level,
            gamemode: snap.gamemode,
            build_height: snap.build_height,
            values,
            field: 9,
            mask_idx: 0,
            mode_idx: 0,
            error: None,
        }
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

    fn triple(&self, base: usize) -> Result<[i32; 3], String> {
        let mut p = [0; 3];
        for i in 0..3 {
            p[i] = parse_coord(&self.values[base + i]).ok_or("Enter all nine coordinates")?;
        }
        Ok(p)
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
        let (a, b, dest) = match (self.triple(0), self.triple(3), self.triple(6)) {
            (Ok(a), Ok(b), Ok(d)) => (a, b, d),
            _ => return self.fail("Enter all nine coordinates"),
        };
        let coords = match source_coords(a, b, min_y, max_y) {
            Ok(c) => c,
            Err(e) => return self.fail(&e),
        };
        // RegionSelectionState.destinationBounds(): dest + (max - min), checked.
        let (lo, hi) = bounds(a, b);
        let mut end = [0i32; 3];
        for i in 0..3 {
            end[i] = match dest[i].checked_add(hi[i] - lo[i]) {
                Some(v) => v,
                None => return self.fail("Clone destination outside build height or world coordinates"),
            };
        }
        if !coord_ok(dest, min_y, max_y) || !coord_ok(end, min_y, max_y) {
            return self.fail("Clone destination outside build height or world coordinates");
        }
        let mask = MASKS[self.mask_idx];
        let mode = MODES[self.mode_idx];
        if mode == "normal" && (0..3).all(|i| lo[i] <= end[i] && dest[i] <= hi[i]) {
            return self.fail("Source and destination overlap; choose force or move");
        }
        self.error = None;
        ScreenAction::Send(format!(
            "/clone {coords} {} {} {} {mask} {mode}",
            dest[0], dest[1], dest[2]
        ))
    }

    fn activate(&mut self, control: usize) -> ScreenAction {
        match control {
            9 => {
                self.mask_idx = (self.mask_idx + 1) % MASKS.len();
                ScreenAction::None
            }
            10 => {
                self.mode_idx = (self.mode_idx + 1) % MODES.len();
                ScreenAction::None
            }
            11 => ScreenAction::Back,
            12 => self.submit(),
            _ => {
                self.field = (control + 1).min(8);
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
                if self.field < 9 {
                    self.values[self.field].pop();
                }
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    pub fn ch(&mut self, c: char) {
        if self.field < 9 && !c.is_control() && (c.is_ascii_digit() || c == '-') && self.values[self.field].len() < 11 {
            self.values[self.field].push(c);
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = panel_rect(size, PANEL_W, PANEL_H);
        for row in 0..3 {
            for i in 0..3 {
                if in_rect(mouse, coord_field(panel, row, i)) {
                    self.field = row * 3 + i;
                    return ScreenAction::None;
                }
            }
        }
        let (mask_r, mode_r) = option_buttons(panel);
        if in_rect(mouse, mask_r) {
            self.field = 9;
            return self.activate(9);
        }
        if in_rect(mouse, mode_r) {
            self.field = 10;
            return self.activate(10);
        }
        let (back, clone) = bottom_buttons(panel);
        if in_rect(mouse, back) {
            return ScreenAction::Back;
        }
        if in_rect(mouse, clone) {
            self.field = 12;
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
        title(d, panel, "Clone region");
        for (row, label) in ["From", "To", "Destination"].iter().enumerate() {
            let y = panel[1] + 26.0 + row as f32 * 28.0;
            d.text(label, [panel[0] + 8.0, y + 6.0], TEXT, false);
            for i in 0..3 {
                self.draw_field(d, coord_field(panel, row, i), row * 3 + i, now_ms);
            }
        }
        let (mask_r, mode_r) = option_buttons(panel);
        button(d, mask_r, &format!("Mask: {}", MASKS[self.mask_idx]), mouse, self.field == 9, true);
        button(d, mode_r, &format!("Behavior: {}", MODES[self.mode_idx]), mouse, self.field == 10, true);
        for (i, text) in [
            mask_help(MASKS[self.mask_idx]),
            mode_help(MODES[self.mode_idx]),
            "Destination is lowest X/Y/Z corner of copied region.",
        ]
        .iter()
        .enumerate()
        {
            let text = fit(d, text, panel[2] - 16.0);
            d.text(&text, [panel[0] + 8.0, panel[1] + 140.0 + i as f32 * 14.0], MUTED, false);
        }
        let materials = self.triple(0).ok().zip(self.triple(3).ok()).and_then(|(a, b)| material_count(a, b, 64, false));
        let hint = materials.map(|(blocks, stacks, remainder, boxes)| format!("{blocks} clone blocks; {stacks} stacks + {remainder}; {boxes} boxes at 64/stack; not consumed"))
            .unwrap_or_else(|| "Region material count unavailable".into());
        d.text(&fit(d, &hint, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 182.0], MUTED, false);
        let (back, clone) = bottom_buttons(panel);
        button(d, back, "Back", mouse, self.field == 11, true);
        button(d, clone, "Clone", mouse, self.field == 12, true);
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
        let shown = fit(d, &self.values[idx], r[2] - 10.0);
        d.text(&shown, [r[0] + 5.0, r[1] + 6.0], TEXT, false);
        if focused && now_ms / 500 % 2 == 0 {
            let cx = r[0] + 5.0 + d.text_width(&shown);
            d.fill([cx, r[1] + 4.0, 1.0, 12.0], TEXT);
        }
    }
}

// --- layout -------------------------------------------------------------------

fn coord_field(panel: [f32; 4], row: usize, i: usize) -> [f32; 4] {
    let r = [panel[0] + 90.0, panel[1] + 26.0 + row as f32 * 28.0, panel[2] - 102.0, 20.0];
    button_row(r, 3, i)
}

fn option_buttons(panel: [f32; 4]) -> ([f32; 4], [f32; 4]) {
    let r = [panel[0] + 8.0, panel[1] + 110.0, panel[2] - 16.0, 20.0];
    (button_row(r, 2, 0), button_row(r, 2, 1))
}

fn bottom_buttons(panel: [f32; 4]) -> ([f32; 4], [f32; 4]) {
    let r = [panel[0] + 8.0, panel[1] + 204.0, panel[2] - 16.0, 20.0];
    (button_row(r, 2, 0), button_row(r, 2, 1))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn screen() -> CloneScreen {
        CloneScreen::new(&world::Snapshot {
            in_world: true,
            permission_level: Some(2),
            build_height: Some((-64, 384)),
            target_block: Some(([0, 64, 0], "stone".into())),
            position: Some([10.0, 64.0, 10.0]),
            ..Default::default()
        })
    }

    #[test]
    fn overlap_requires_force_or_move_and_height_is_checked() {
        let mut s = screen();
        s.values[3] = "1".into();
        s.values[6] = "1".into();
        s.values[7] = "64".into();
        s.values[8] = "0".into();
        assert_eq!(s.submit(), ScreenAction::None);
        assert!(s.error.as_deref().unwrap().contains("overlap"));
        for mode in [1, 2] {
            s.mode_idx = mode;
            assert!(matches!(s.submit(), ScreenAction::Send(_)));
        }
        s.mode_idx = 0;
        s.values[6] = "2".into();
        assert!(matches!(s.submit(), ScreenAction::Send(_)));
        s.build_height = Some((i32::MAX, 2));
        assert_eq!(s.submit(), ScreenAction::None);
        assert_eq!(s.error.as_deref(), Some("Invalid world build height"));
    }

    #[test]
    fn submit_sends_clone_command() {
        let mut s = screen();
        // source 0,64,0 → 1,65,1 (8 blocks); destination 10,64,10.
        s.values[3] = "1".into();
        s.values[4] = "65".into();
        s.values[5] = "1".into();
        assert_eq!(
            s.submit(),
            ScreenAction::Send("/clone 0 64 0 1 65 1 10 64 10 replace normal".into())
        );
        s.mask_idx = 1;
        s.mode_idx = 2;
        assert_eq!(
            s.submit(),
            ScreenAction::Send("/clone 0 64 0 1 65 1 10 64 10 masked move".into())
        );
    }

    #[test]
    fn destination_bounds_checked() {
        let mut s = screen();
        s.values[3] = "1".into();
        s.values[4] = "65".into();
        s.values[5] = "1".into();
        // Destination end = dest + (1,1,1); y end 320 > max 319 → refuse.
        s.values[6] = "0".into();
        s.values[7] = "319".into();
        s.values[8] = "0".into();
        assert!(matches!(s.submit(), ScreenAction::None));
        assert_eq!(
            s.error.as_deref(),
            Some("Clone destination outside build height or world coordinates")
        );
        // i32 overflow on dest + span → fail-closed, no wrap.
        s.values[6] = "2147483647".into();
        s.values[7] = "64".into();
        s.values[8] = "0".into();
        assert!(matches!(s.submit(), ScreenAction::None));
        assert_eq!(
            s.error.as_deref(),
            Some("Clone destination outside build height or world coordinates")
        );
    }

    #[test]
    fn source_cap_and_gates() {
        let mut s = screen();
        s.values[3] = "32768".into();
        assert!(matches!(s.submit(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Region too large; max 32768 blocks"));
        let mut s = CloneScreen::new(&world::Snapshot::default());
        assert_eq!(s.submit(), ScreenAction::Toast("Only available in a world".into()));
        let mut s = CloneScreen::new(&world::Snapshot { in_world: true, ..Default::default() });
        assert_eq!(s.submit(), ScreenAction::Toast("Requires permission level 2".into()));
        let mut s = screen();
        s.values[0].clear();
        assert!(matches!(s.submit(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Enter all nine coordinates"));
    }

    #[test]
    fn cycles_input_and_draw() {
        let mut s = screen();
        s.key("key.keyboard.enter", 0); // field starts at 9 (mask)
        assert_eq!(s.mask_idx, 1);
        s.key("key.keyboard.tab", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.mode_idx, 1);
        s.field = 0;
        s.values[0].clear();
        s.ch('-');
        s.ch('5');
        s.ch('a');
        assert_eq!(s.values[0], "-5");
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Clone region"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "Mask: masked"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "Behavior: force"));
        assert_eq!(d.clip_depth, 0);
    }
}
