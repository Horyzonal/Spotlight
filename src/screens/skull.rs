//! Player skull screen — port of ui/PlayerSkullScreen.kt (StorageScreen rows).
//! Enter a username or dashed UUID (HeadDatabase.validPlayer), Resolve, then
//! Give skull. Give is server-authoritative: the command lands in
//! `pending_give` for the coordinator's `send_chat` (client_tick_post); the
//! screen stays open like Kotlin's notify-and-stay.
//!
//! Deviations (documented per plan):
//!   validates locally and the /give profile stays unresolved (name or UUID);
//!   the server resolves textures. Kotlin's async lookup + connection-change
//!   guard collapse into this synchronous validation. Upgrade if a resolver
//!   host call ever lands.
//! - Give uses `/give` (server-authoritative) instead of Kotlin's creative
//!   packet path (ClientItemStorage.give).

use super::{draw_panel, error_line, list_panel, screen_bg, title, List, Row, ScreenAction};

pub struct SkullScreen {
    value: String,
    resolved: bool,
    description: String,
    list: List,
    error: Option<String>,
    /// Coordinator: `send_chat` in client_tick_post, then clear. Screen stays open.
    pub pending_give: Option<String>,
}

impl SkullScreen {
    pub fn new() -> Self {
        let mut s = SkullScreen {
            value: String::new(),
            resolved: false,
            description: "No player resolved".into(),
            list: List::new(Vec::new()),
            error: None,
            pending_give: None,
        };
        s.rebuild();
        s
    }

    fn rebuild(&mut self) {
        let shown = if self.value.is_empty() { "Enter username or dashed UUID" } else { &self.value };
        self.list.set_rows(vec![
            Row::Label("Enter a Minecraft username (1..16) or dashed UUID.".into()),
            Row::Label("No client Mojang lookup; the server resolves the profile.".into()),
            Row::Label(format!("{shown} · {}", self.description)),
            Row::Buttons(vec!["Resolve".into(), "Back".into()]),
            Row::Buttons(vec!["Give skull".into(), "Head database".into()]),
            Row::Label("Give needs Creative mode and free inventory capacity; never replaces slots.".into()),
        ]);
    }

    /// Actions: 0 Resolve, 1 Back, 2 Give skull, 3 Head database.
    fn activate(&mut self, action: usize) -> ScreenAction {
        match action {
            0 => {
                self.resolve();
                ScreenAction::None
            }
            1 => ScreenAction::Back,
            2 => {
                self.give();
                ScreenAction::None
            }
            3 => ScreenAction::Open("heads"),
            _ => ScreenAction::None,
        }
    }

    fn resolve(&mut self) {
        if valid_player(&self.value) {
            self.resolved = true;
            self.description = format!("{} · Ready to give", self.value);
            self.error = None;
        } else {
            self.resolved = false;
            self.error = Some("Invalid Minecraft username or dashed UUID".into());
        }
        self.rebuild();
    }

    fn give(&mut self) {
        if !self.resolved {
            self.error = Some("Resolve a player first".into());
        } else {
            self.pending_give = Some(skull_command(&self.value));
            self.description = "Creative copy requested".into();
            self.error = None;
        }
        self.rebuild();
    }

    fn edited(&mut self) {
        self.resolved = false;
        self.description = "Ready to resolve".into();
        self.rebuild();
    }

    pub fn key(&mut self, key: &str, _modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.backspace" => {
                self.value.pop();
                self.edited();
                ScreenAction::None
            }
            // Space types into the value (ch); not a button activation.
            "key.keyboard.space" => ScreenAction::None,
            _ => match self.list.key(key) {
                Some(a) => self.activate(a),
                None => ScreenAction::None,
            },
        }
    }

    pub fn ch(&mut self, c: char) {
        if !c.is_control() && self.value.encode_utf16().count() < 36 {
            self.value.push(c);
            self.edited();
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = list_panel(size, &self.list, 400.0);
        match self.list.click(mouse, panel) {
            Some(a) => self.activate(a),
            None => ScreenAction::None,
        }
    }

    pub fn scroll(&mut self, delta: f64) {
        self.list.scroll(delta);
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = list_panel(size, &self.list, 400.0);
        draw_panel(d, panel);
        title(d, panel, "Get player skull");
        self.list.draw(d, panel, mouse);
        if let Some(e) = &self.error {
            error_line(d, size, e);
        }
    }
}

/// HeadDatabase.validPlayer: `[A-Za-z0-9_]{1,16}` or a dashed hex UUID
/// (UUID.fromString accepts any hex digits; no version/variant gate).
pub fn valid_player(v: &str) -> bool {
    let name = !v.is_empty() && v.len() <= 16 && v.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_');
    name || is_dashed_uuid(v)
}

fn is_dashed_uuid(v: &str) -> bool {
    let b = v.as_bytes();
    if b.len() != 36 {
        return false;
    }
    for (i, &c) in b.iter().enumerate() {
        if matches!(i, 8 | 13 | 18 | 23) {
            if c != b'-' {
                return false;
            }
        } else if !(c as char).is_ascii_hexdigit() {
            return false;
        }
    }
    true
}

/// `/give @s minecraft:player_head[minecraft:profile=…]` with an unresolved
/// name or UUID profile (heads::give_command format minus textures/custom name).
/// Caller validates with [`valid_player`] first.
pub fn skull_command(value: &str) -> String {
    let profile = if value.contains('-') {
        let hex: String = value.chars().filter(|c| *c != '-').collect();
        let mut ints = [0i32; 4];
        for (i, slot) in ints.iter_mut().enumerate() {
            *slot = u32::from_str_radix(&hex[i * 8..i * 8 + 8], 16).unwrap_or(0) as i32;
        }
        let [a, b, c, d] = ints;
        format!("{{id:[I;{a},{b},{c},{d}]}}")
    } else {
        let name = serde_json::to_string(value).unwrap_or_else(|_| "\"\"".into());
        format!("{{name:{name}}}")
    };
    format!("/give @s minecraft:player_head[minecraft:profile={profile}]")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    #[test]
    fn valid_player_names_and_uuids() {
        assert!(valid_player("Notch"));
        assert!(valid_player("a_b_9"));
        assert!(valid_player(&"x".repeat(16)));
        assert!(!valid_player(&"x".repeat(17)));
        assert!(!valid_player(""));
        assert!(!valid_player("bad name"));
        assert!(!valid_player("é"));
        assert!(valid_player("8667ba71-b85a-4004-af54-457a9734eed7"));
        assert!(!valid_player("8667ba71-b85a-4004-af54-457a9734eed"));
        assert!(!valid_player("8667ba71b85a4004af54457a9734eed7"));
        assert!(!valid_player("zzzzzzzz-b85a-4004-af54-457a9734eed7"));
    }

    #[test]
    fn skull_command_formats() {
        assert_eq!(
            skull_command("Notch"),
            "/give @s minecraft:player_head[minecraft:profile={name:\"Notch\"}]"
        );
        assert_eq!(
            skull_command("8667ba71-b85a-4004-af54-457a9734eed7"),
            "/give @s minecraft:player_head[minecraft:profile={id:[I;-2040022415,-1202044924,-1353431686,-1758138665]}]"
        );
    }

    #[test]
    fn resolve_then_give_queues_command_and_stays_open() {
        let mut s = SkullScreen::new();
        for c in "Notch".chars() {
            s.ch(c);
        }
        // Give before resolve fails closed.
        s.list.sel = 2;
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert!(s.pending_give.is_none());
        assert_eq!(s.error.as_deref(), Some("Resolve a player first"));
        // Resolve (action 0).
        s.list.sel = 0;
        s.key("key.keyboard.enter", 0);
        assert!(s.resolved);
        s.list.sel = 2;
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert_eq!(s.pending_give.as_deref(), Some(skull_command("Notch").as_str()));
    }

    #[test]
    fn invalid_resolve_and_edit_invalidates() {
        let mut s = SkullScreen::new();
        for c in "bad name".chars() {
            s.ch(c);
        }
        s.list.sel = 0;
        s.key("key.keyboard.enter", 0);
        assert!(!s.resolved);
        assert!(s.error.is_some());
        // Clear the bad value, then type a valid name.
        for _ in 0..8 {
            s.key("key.keyboard.backspace", 0);
        }
        for c in "Notch".chars() {
            s.ch(c);
        }
        assert_eq!(s.value, "Notch");
        assert!(!s.resolved);
        s.list.sel = 0;
        s.key("key.keyboard.enter", 0);
        assert!(s.resolved);
        s.key("key.keyboard.backspace", 0);
        assert!(!s.resolved);
    }

    #[test]
    fn navigation_actions() {
        let mut s = SkullScreen::new();
        s.list.sel = 3;
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Open("heads"));
        s.list.sel = 1;
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Back);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
    }

    #[test]
    fn draw_smoke() {
        let mut s = SkullScreen::new();
        for c in "Notch".chars() {
            s.ch(c);
        }
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        let texts: Vec<&str> = d.texts.iter().map(|(t, _, _)| t.as_str()).collect();
        assert!(texts.contains(&"Get player skull"));
        assert!(texts.iter().any(|t| t.contains("Notch")));
        assert!(texts.contains(&"Give skull"));
        assert_eq!(d.clip_depth, 0);
    }
}
