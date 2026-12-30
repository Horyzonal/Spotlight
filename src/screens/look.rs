//! Look screen — port of ui/LookScreen.kt ("rotate only") plus the pure parts
//! of platform/LookActions.kt. Rotation is a client write (`entity_set_rotation`
//! needs `&mut` host), so direction/coordinate picks queue `pending_look`
//! (yaw, pitch); the coordinator drains it in `client_tick_post` on the local
//! player's entity, then closes the screen.
//!
//! Deviations (SDK pin): LookHeads is dropped — `level_online_players` is
//! server-side, no client player-list read exists. Saved locations route to the
//! locations screen (`Open("locations")`) instead of a private sub-screen.
//! The 256-block look ray is the crosshair reach read (world.rs).

use crate::world;

use super::{draw_panel, error_line, list_panel, panel_rect, screen_bg, title, List, Row, ScreenAction, BTN, MUTED, TEXT};

pub const DIRECTIONS: [&str; 10] = [
    "North", "Northeast", "East", "Southeast", "South", "Southwest", "West", "Northwest", "Up", "Down",
];

/// LookActions.lookRotation: yaw/pitch (degrees) facing `target` from `eye`.
pub fn look_rotation(eye: [f64; 3], target: [f64; 3], yaw: f32) -> Result<[f32; 2], String> {
    if !(eye.iter().all(|v| v.is_finite()) && target.iter().all(|v| v.is_finite()) && yaw.is_finite()) {
        return Err("Coordinates and yaw must be finite".into());
    }
    let (dx, dy, dz) = (target[0] - eye[0], target[1] - eye[1], target[2] - eye[2]);
    if !(dx.is_finite() && dy.is_finite() && dz.is_finite()) {
        return Err("Target is too far away".into());
    }
    if dx == 0.0 && dy == 0.0 && dz == 0.0 {
        return Err("Target coincides with your eye position".into());
    }
    let horizontal = dx.hypot(dz);
    let yaw = if horizontal == 0.0 { yaw } else { (-dx).atan2(dz).to_degrees() as f32 };
    let pitch = -(dy.atan2(horizontal)).to_degrees() as f32;
    Ok([yaw, pitch])
}

/// LookActions.lookDirection: fixed yaw/pitch per cardinal; Up/Down keep yaw.
pub fn look_direction(name: &str, yaw: f32) -> Result<[f32; 2], String> {
    if !yaw.is_finite() {
        return Err("Yaw must be finite".into());
    }
    let rot = match name.trim().to_lowercase().as_str() {
        "n" | "north" => [180.0, 0.0],
        "ne" | "northeast" | "north-east" => [-135.0, 0.0],
        "e" | "east" => [-90.0, 0.0],
        "se" | "southeast" | "south-east" => [-45.0, 0.0],
        "s" | "south" => [0.0, 0.0],
        "sw" | "southwest" | "south-west" => [45.0, 0.0],
        "w" | "west" => [90.0, 0.0],
        "nw" | "northwest" | "north-west" => [135.0, 0.0],
        "up" => [yaw, -90.0],
        "down" => [yaw, 90.0],
        _ => return Err("Choose North, Northeast, East, Southeast, South, Southwest, West, Northwest, Up or Down".into()),
    };
    Ok(rot)
}

/// Kotlin number grammar: `[+-]?(digits(.digits?)?|.digits)(e[+-]?digits)?`.
/// Hand-rolled — no regex dep; f64::parse alone would also take inf/NaN.
pub(crate) fn valid_number(s: &str) -> bool {
    let b = s.as_bytes();
    let mut i = 0;
    if matches!(b.first(), Some(b'+') | Some(b'-')) {
        i += 1;
    }
    let start = i;
    while i < b.len() && b[i].is_ascii_digit() {
        i += 1;
    }
    let int_digits = i - start;
    let mut frac_digits = 0;
    if i < b.len() && b[i] == b'.' {
        i += 1;
        let fs = i;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
        frac_digits = i - fs;
    }
    if int_digits == 0 && frac_digits == 0 {
        return false;
    }
    if i < b.len() && (b[i] == b'e' || b[i] == b'E') {
        i += 1;
        if matches!(b.get(i), Some(b'+') | Some(b'-')) {
            i += 1;
        }
        let es = i;
        while i < b.len() && b[i].is_ascii_digit() {
            i += 1;
        }
        if i == es {
            return false;
        }
    }
    i == b.len()
}

/// LookActions.parseLookCoordinates: three numbers, `~` offsets relative to feet.
pub fn parse_look_coordinates(text: &str, feet: [f64; 3]) -> Result<[f64; 3], String> {
    let msg = "Enter three coordinates: X Y Z; decimals and ~ offsets supported";
    if text.chars().count() > 512 {
        return Err(msg.into());
    }
    let parts: Vec<&str> = text.trim().split_whitespace().collect();
    if parts.len() != 3 {
        return Err(msg.into());
    }
    let mut out = [0.0; 3];
    for (index, part) in parts.into_iter().enumerate() {
        let relative = part.starts_with('~');
        let value = if relative { &part[1..] } else { part };
        if !((relative && value.is_empty()) || valid_number(value)) {
            return Err(format!("Invalid coordinate: {part}"));
        }
        let offset = if value.is_empty() { 0.0 } else { value.parse::<f64>().map_err(|_| format!("Invalid coordinate: {part}"))? };
        let result = offset + if relative { feet[index] } else { 0.0 };
        if !(offset.is_finite() && result.is_finite()) {
            return Err("Coordinates must be finite".into());
        }
        out[index] = result;
    }
    Ok(out)
}

enum Mode {
    Main,
    Coords(String),
}

pub struct LookScreen {
    dimension: Option<String>,
    player: Option<u128>,
    feet: Option<[f64; 3]>,
    eye: Option<[f64; 3]>,
    yaw: Option<f32>,
    list: List,
    mode: Mode,
    error: Option<String>,
    /// Coordinator: `entity_set_rotation(entity, yaw, pitch)` in client_tick_post.
    pub pending_look: Option<[f32; 2]>,
}

impl LookScreen {
    pub fn new(snap: &world::Snapshot) -> Self {
        let feet = snap.position.filter(|_| snap.in_world);
        let eye = feet.zip(snap.eye_height).map(|(p, height)| [p[0], p[1] + height as f64, p[2]]);
        let list = List::new(Self::rows(eye));
        LookScreen { dimension: snap.dimension.clone(), player: snap.uuid, feet, eye, yaw: snap.yaw_pitch.filter(|_| snap.in_world).map(|(y, _)| y), list, mode: Mode::Main, error: None, pending_look: None }
    }

    /// Refresh before input and before draining rotation; discard writes across transitions.
    pub fn refresh(&mut self, snap: &world::Snapshot) {
        if !snap.in_world || self.dimension != snap.dimension || self.player != snap.uuid {
            self.pending_look = None;
        }
        self.dimension = snap.dimension.clone();
        self.player = snap.uuid;
        self.feet = snap.position.filter(|_| snap.in_world);
        self.eye = self.feet.zip(snap.eye_height).map(|(p, height)| [p[0], p[1] + height as f64, p[2]]);
        self.yaw = snap.yaw_pitch.filter(|_| snap.in_world).map(|(y, _)| y);
        self.list.set_rows(Self::rows(self.eye));
    }

    fn rows(eye: Option<[f64; 3]>) -> Vec<Row> {
        let mut rows = Vec::new();
        match eye {
            Some(e) => {
                rows.push(Row::Label(format!("Your eye X: {}", e[0])));
                rows.push(Row::Label(format!("Your eye Y: {}", e[1])));
                rows.push(Row::Label(format!("Your eye Z: {}", e[2])));
            }
            None => rows.push(Row::Label("Join a world first".into())),
        }
        rows.push(Row::Buttons(vec!["Coordinates · C · X Y Z / ~ offsets".into()]));
        rows.push(Row::Buttons(vec!["Saved locations · L".into()]));
        for pair in DIRECTIONS.chunks(2) {
            rows.push(Row::Buttons(pair.iter().map(|s| s.to_string()).collect()));
        }
        rows.push(Row::Buttons(vec!["Close · Esc".into()]));
        rows.push(Row::Label("Tab / Shift+Tab choose · Enter activate".into()));
        rows
    }

    /// Actions: 0 coords prompt, 1 saved locations, 2+i direction i, 12 close.
    fn activate(&mut self, action: usize) -> ScreenAction {
        match action {
            0 => {
                self.mode = Mode::Coords(String::new());
                self.error = None;
                ScreenAction::None
            }
            1 => ScreenAction::Open("locations"),
            12 => ScreenAction::Close,
            n if (2..12).contains(&n) => self.rotate(DIRECTIONS[n - 2]),
            _ => ScreenAction::None,
        }
    }

    fn rotate(&mut self, name: &str) -> ScreenAction {
        let Some(yaw) = self.yaw else {
            return ScreenAction::Toast("Join a world first".into());
        };
        match look_direction(name, yaw) {
            Ok(rot) => {
                self.pending_look = Some(rot);
                ScreenAction::Close
            }
            Err(e) => ScreenAction::Toast(e),
        }
    }

    fn apply_coords(&mut self, text: &str) -> ScreenAction {
        let (Some(feet), Some(eye), Some(yaw)) = (self.feet, self.eye, self.yaw) else {
            return ScreenAction::Toast("Join a world first".into());
        };
        let target = match parse_look_coordinates(text, feet) {
            Ok(t) => t,
            Err(e) => {
                self.error = Some(e);
                return ScreenAction::None;
            }
        };
        match look_rotation(eye, target, yaw) {
            Ok(rot) => {
                self.pending_look = Some(rot);
                ScreenAction::Close
            }
            Err(e) => {
                self.error = Some(e);
                ScreenAction::None
            }
        }
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        if let Mode::Coords(input) = &mut self.mode {
            match key {
                "key.keyboard.escape" => {
                    self.mode = Mode::Main;
                    self.error = None;
                    return ScreenAction::None;
                }
                "key.keyboard.backspace" => {
                    input.pop();
                    return ScreenAction::None;
                }
                "key.keyboard.enter" | "key.keyboard.keypad.enter" => {
                    let text = input.clone();
                    return self.apply_coords(&text);
                }
                _ => return ScreenAction::None,
            }
        }
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.c" if modifiers == 0 => self.activate(0),
            "key.keyboard.l" if modifiers == 0 => ScreenAction::Open("locations"),
            _ => match self.list.key(key) {
                Some(action) => self.activate(action),
                None => ScreenAction::None,
            },
        }
    }

    pub fn ch(&mut self, c: char) {
        if let Mode::Coords(input) = &mut self.mode {
            if !c.is_control() && input.chars().count() < 512 {
                input.push(c);
            }
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        if matches!(self.mode, Mode::Coords(_)) {
            return ScreenAction::None; // keyboard-only prompt
        }
        let panel = list_panel(size, &self.list, 360.0);
        match self.list.click(mouse, panel) {
            Some(action) => self.activate(action),
            None => ScreenAction::None,
        }
    }

    pub fn scroll(&mut self, delta: f64) {
        if matches!(self.mode, Mode::Main) {
            self.list.scroll(delta);
        }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        match &self.mode {
            Mode::Main => {
                let panel = list_panel(size, &self.list, 360.0);
                draw_panel(d, panel);
                title(d, panel, "Look · rotate only");
                self.list.draw(d, panel, mouse);
            }
            Mode::Coords(input) => {
                let panel = panel_rect(size, 360.0, 96.0);
                draw_panel(d, panel);
                title(d, panel, "Look at coordinates");
                let [x, y, w, _] = panel;
                d.fill([x + 8.0, y + 30.0, w - 16.0, 20.0], BTN);
                let shown = super::fit(d, input, w - 30.0);
                d.text(&shown, [x + 13.0, y + 36.0], TEXT, false);
                if now_ms / 500 % 2 == 0 {
                    let cx = x + 13.0 + d.text_width(&shown);
                    d.fill([cx, y + 34.0, 1.0, 12.0], TEXT);
                }
                d.text("Exact X Y Z; ~ relative to feet; Enter apply", [x + 8.0, y + 58.0], MUTED, false);
                d.text("Esc back", [x + 8.0, y + 72.0], MUTED, false);
            }
        }
        if let Some(e) = &self.error {
            error_line(d, size, e);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn snap() -> world::Snapshot {
        world::Snapshot {
            in_world: true,
            position: Some([0.0, 64.0, 0.0]),
            eye_height: Some(1.62),
            yaw_pitch: Some((0.0, 0.0)),
            ..Default::default()
        }
    }

    #[test]
    fn refresh_discards_rotation_on_dimension_or_player_change() {
        let mut initial = snap();
        initial.dimension = Some("minecraft:overworld".into());
        initial.uuid = Some(1);
        let mut s = LookScreen::new(&initial);
        assert_eq!(s.rotate("up"), ScreenAction::Close);
        initial.dimension = Some("minecraft:the_nether".into());
        s.refresh(&initial);
        assert!(s.pending_look.is_none());
        s.rotate("up");
        initial.uuid = Some(2);
        s.refresh(&initial);
        assert!(s.pending_look.is_none());
        initial.in_world = false; // Even a stale populated snapshot cannot grant access.
        s.refresh(&initial);
        assert!(matches!(s.rotate("up"), ScreenAction::Toast(_)));
        assert!(matches!(s.apply_coords("1 2 3"), ScreenAction::Toast(_)));
        assert!(s.pending_look.is_none());
    }

    #[test]
    fn unknown_eye_never_uses_feet_as_eye() {
        let mut initial = snap();
        initial.eye_height = None;
        let mut s = LookScreen::new(&initial);
        assert!(matches!(s.apply_coords("1 2 3"), ScreenAction::Toast(_)));
        assert!(s.pending_look.is_none());
        assert_eq!(s.rotate("north"), ScreenAction::Close);
    }

    #[test]
    fn directions_match_kotlin() {
        for (name, want) in [
            ("North", [180.0, 0.0]), ("n", [180.0, 0.0]),
            ("Northeast", [-135.0, 0.0]), ("north-east", [-135.0, 0.0]),
            ("East", [-90.0, 0.0]), ("Southeast", [-45.0, 0.0]),
            ("South", [0.0, 0.0]), ("Southwest", [45.0, 0.0]),
            ("West", [90.0, 0.0]), ("Northwest", [135.0, 0.0]),
        ] {
            assert_eq!(look_direction(name, 12.0).unwrap(), want, "{name}");
        }
        assert_eq!(look_direction("up", 12.0).unwrap(), [12.0, -90.0]);
        assert_eq!(look_direction(" DOWN ", 12.0).unwrap(), [12.0, 90.0]);
        assert!(look_direction("sideways", 0.0).is_err());
        assert!(look_direction("up", f32::NAN).is_err());
    }

    #[test]
    fn rotation_faces_target() {
        // South of eye (+z): yaw 0, level pitch.
        assert_eq!(look_rotation([0.0, 64.0, 0.0], [0.0, 64.0, 10.0], 90.0).unwrap(), [0.0, 0.0]);
        // East (+x): yaw -90.
        assert_eq!(look_rotation([0.0, 64.0, 0.0], [10.0, 64.0, 0.0], 0.0).unwrap(), [-90.0, 0.0]);
        // Straight up keeps yaw, pitch -90.
        assert_eq!(look_rotation([0.0, 64.0, 0.0], [0.0, 74.0, 0.0], 42.0).unwrap(), [42.0, -90.0]);
        // Below: pitch +90.
        assert_eq!(look_rotation([0.0, 64.0, 0.0], [0.0, 54.0, 0.0], 42.0).unwrap(), [42.0, 90.0]);
        assert!(look_rotation([0.0, 64.0, 0.0], [0.0, 64.0, 0.0], 0.0).is_err()); // coincides
        assert!(look_rotation([0.0, 64.0, 0.0], [f64::NAN, 0.0, 0.0], 0.0).is_err());
        assert!(look_rotation([0.0, 64.0, 0.0], [1.0, 64.0, 1.0], f32::NAN).is_err());
    }

    #[test]
    fn coordinates_absolute_relative_and_bad() {
        let feet = [10.0, 64.0, -5.0];
        assert_eq!(parse_look_coordinates("1 2 3", feet).unwrap(), [1.0, 2.0, 3.0]);
        assert_eq!(parse_look_coordinates("~ ~1 ~-2", feet).unwrap(), [10.0, 65.0, -7.0]);
        assert_eq!(parse_look_coordinates("+.5 1. 1e2", feet).unwrap(), [0.5, 1.0, 100.0]);
        assert_eq!(parse_look_coordinates("~1.5e1 ~ ~", feet).unwrap(), [25.0, 64.0, -5.0]);
        assert!(parse_look_coordinates("1 2", feet).is_err());
        assert!(parse_look_coordinates("1 2 3 4", feet).is_err());
        assert!(parse_look_coordinates("1 nan 3", feet).is_err());
        assert!(parse_look_coordinates("1 inf 3", feet).is_err());
        assert!(parse_look_coordinates("1 1e999 3", feet).is_err()); // overflows to inf
        assert!(parse_look_coordinates("1 2 3;", feet).is_err());
        assert!(parse_look_coordinates(&"1 ".repeat(300), feet).is_err()); // >512 chars
    }

    #[test]
    fn direction_pick_queues_rotation_and_closes() {
        let mut s = LookScreen::new(&snap());
        // sel 0 = coords, 1 = locations, 2 = North.
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.down", 0);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Close);
        assert_eq!(s.pending_look, Some([180.0, 0.0]));
    }

    #[test]
    fn shortcuts_and_locations_route() {
        let mut s = LookScreen::new(&snap());
        assert_eq!(s.key("key.keyboard.l", 0), ScreenAction::Open("locations"));
        assert_eq!(s.key("key.keyboard.c", 0), ScreenAction::None);
        assert!(matches!(s.mode, Mode::Coords(_)));
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::None); // prompt → main
        assert!(matches!(s.mode, Mode::Main));
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        // Ctrl+C is not the shortcut.
        assert_eq!(s.key("key.keyboard.c", 2), ScreenAction::None);
        assert!(matches!(s.mode, Mode::Main));
    }

    #[test]
    fn coords_prompt_applies_relative_target() {
        let mut s = LookScreen::new(&snap());
        s.key("key.keyboard.c", 0);
        for c in "~ ~ ~10".chars() {
            s.ch(c);
        }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Close);
        // Target (0, 64, 10) from eye (0, 65.62, 0): south, slightly down.
        let rot = s.pending_look.unwrap();
        assert_eq!(rot[0], 0.0);
        assert!(rot[1] > 0.0 && rot[1] < 90.0);
    }

    #[test]
    fn bad_coords_show_error_and_stay() {
        let mut s = LookScreen::new(&snap());
        s.key("key.keyboard.c", 0);
        for c in "1 2x".chars() {
            s.ch(c);
        }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert!(s.error.is_some());
        assert!(matches!(s.mode, Mode::Coords(_)));
        s.key("key.keyboard.backspace", 0); // "1 2"
        s.ch(' ');
        s.ch('3'); // "1 2 3"
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Close);
    }

    #[test]
    fn no_world_fails_closed() {
        let mut s = LookScreen::new(&world::Snapshot::default());
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None); // coords opens
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Toast("Join a world first".into()));
        assert!(s.pending_look.is_none());
    }

    #[test]
    fn click_direction_and_close() {
        let mut s = LookScreen::new(&snap());
        let panel = list_panel(SIZE, &s.list, 360.0);
        // Eye texts 3×14, coords 24, locations 24 → first direction row y+26+90.
        let y = panel[1] + 26.0 + 42.0 + 48.0 + 5.0;
        assert_eq!(s.click([panel[0] + 20.0, y], SIZE), ScreenAction::Close);
        assert_eq!(s.pending_look, Some([180.0, 0.0])); // North
    }

    #[test]
    fn draw_main_and_prompt() {
        let mut s = LookScreen::new(&snap());
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        let texts: Vec<&str> = d.texts.iter().map(|(t, _, _)| t.as_str()).collect();
        assert!(texts.contains(&"Look · rotate only"));
        assert!(texts.iter().any(|t| t.starts_with("Your eye X:")));
        assert!(texts.contains(&"North"));
        assert!(texts.contains(&"Down"));
        assert_eq!(d.clip_depth, 0);
        s.key("key.keyboard.c", 0);
        s.ch('~');
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [0.0, 0.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "~"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "Look at coordinates"));
    }
}
