//! About screen — port of ui/AboutScreen.kt. pfp, "Made by Horyzon", version,
//! website, source, homepage, Back. Pure draw; no host calls.
//!
//! copy and toast until the coordinator routes About URLs to `host.open_url`.
//!
//! Coordinator: stitch the pfp into the GUI atlas before drawing — register
//! atlas `spotlight:pfp` via `register_texture_atlases` with definition
//! `assets/spotlight/atlases/pfp.json` = `{"sources":[{"type":"single",
//! "resource":"spotlight:gui/pfp"}]}` (the 800×800 asset exceeds the 256px
//! `register_runtime_sprites` cap). [`PFP_SPRITE`] is exactly what
//! `TextureAtlasRegistration::sprite_name` yields for that atlas + sprite.

use super::{button, draw_panel, in_rect, panel_rect, screen_bg, ScreenAction, MUTED, TEXT};

/// GUI-atlas name of `spotlight:gui/pfp` inside atlas `spotlight:pfp`.
pub const PFP_SPRITE: &str = "spotlight:gui/atlases/pfp/spotlight/gui/pfp";
/// Coordinator keeps Cargo and Horizon release versions aligned.
const VERSION: &str = env!("CARGO_PKG_VERSION");

const WEBSITE: &str = "https://hory.zone/";
const SOURCE: &str = "https://codeberg.org/horyzon/Spotlight/";

// Both Horizon and Fabric manifests currently point the homepage at the source.
const HOMEPAGE: &str = SOURCE;
const BACK: usize = 3;

pub struct AboutScreen {
    sel: usize,
    /// Coordinator: `set_clipboard_text` inside the input hook, then clear.
    pub pending_clipboard: Option<String>,
}

impl AboutScreen {
    pub fn new() -> Self {
        AboutScreen { sel: 0, pending_clipboard: None }
    }

    fn panel(size: [f32; 2]) -> [f32; 4] {
        let [x, y, w, _] = panel_rect(size, 360.0, 224.0);
        [x.floor(), y.floor(), w, 220.0]
    }
    fn button_rect(panel: [f32; 4], row: usize) -> [f32; 4] {
        let y = if row == BACK { panel[1] + 188.0 } else { panel[1] + 112.0 + row as f32 * 24.0 };
        [panel[0] + 12.0, y, panel[2] - 24.0, 20.0]
    }

    fn activate(&mut self) -> ScreenAction {
        match self.sel {
            0 => self.copy_link(WEBSITE),
            1 => self.copy_link(SOURCE),
            2 => self.copy_link(HOMEPAGE),
            _ => ScreenAction::Back,
        }
    }

    fn copy_link(&mut self, url: &str) -> ScreenAction {
        self.pending_clipboard = Some(url.to_owned());
        ScreenAction::Toast(format!("Link copied: {url}"))
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let shift = modifiers & 1 != 0;
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.up" => {
                self.sel = self.sel.saturating_sub(1);
                ScreenAction::None
            }
            "key.keyboard.down" => {
                self.sel = (self.sel + 1).min(BACK);
                ScreenAction::None
            }
            "key.keyboard.tab" => {
                self.sel = (self.sel + if shift { BACK } else { 1 }) % (BACK + 1);
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => self.activate(),
            _ => ScreenAction::None,
        }
    }

    pub fn ch(&mut self, _c: char) {}

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = Self::panel(size);
        for row in 0..=BACK {
            if in_rect(mouse, Self::button_rect(panel, row)) {
                self.sel = row;
                return self.activate();
            }
        }
        ScreenAction::None
    }

    pub fn scroll(&mut self, _delta: f64) {}

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = Self::panel(size);
        draw_panel(d, panel);
        let [x, y, w, _] = panel;
        // pfp: full 800×800 texture scaled to Kotlin's 64×64 slot.
        let dst = [x + 12.0, y + 12.0, 64.0, 64.0];
        if !d.sprite(PFP_SPRITE, [0.0, 0.0, 800.0, 800.0], dst, None) {
            // Missing sprite (atlas not registered): plain placeholder square.
            d.fill(dst, super::BTN_HOT);
        }
        d.text("Spotlight", [x + 88.0, y + 20.0], TEXT, false);
        d.text("Made by Horyzon", [x + 88.0, y + 38.0], TEXT, false);
        let version = super::fit(d, &format!("Version {VERSION}"), (w - 100.0).max(0.0));
        d.text(&version, [x + 88.0, y + 56.0], MUTED, false);
        for (row, label) in ["Personal website", "Source repository", "Mod homepage", "Back"].iter().enumerate() {
            button(d, Self::button_rect(panel, row), label, mouse, self.sel == row, true);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    #[test]
    fn matches_horizon_metadata() {
        let manifest = include_str!("../../horizon-mod.toml");
        assert_eq!(VERSION, env!("CARGO_PKG_VERSION"));
        assert_eq!(crate::heads::UA, format!("Spotlight/{VERSION} (Minecraft head browser)"));
        assert!(manifest.contains(&format!("homepage = \"{HOMEPAGE}\"")));
    }

    #[test]
    fn links_copy_and_toast() {
        let mut s = AboutScreen::new();
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Toast(format!("Link copied: {WEBSITE}")));
        assert_eq!(s.pending_clipboard.as_deref(), Some(WEBSITE));
        s.key("key.keyboard.down", 0);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Toast(format!("Link copied: {SOURCE}")));
        assert_eq!(s.pending_clipboard.as_deref(), Some(SOURCE));
    }

    #[test]
    fn back_and_escape() {
        let mut s = AboutScreen::new();
        for _ in 0..BACK { s.key("key.keyboard.down", 0); }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Back);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        // Down clamps at Back, up at website.
        s.key("key.keyboard.down", 0);
        assert_eq!(s.sel, BACK);
        for _ in 0..5 {
            s.key("key.keyboard.up", 0);
        }
        assert_eq!(s.sel, 0);
    }

    #[test]
    fn tab_cycles_with_shift() {
        let mut s = AboutScreen::new();
        s.key("key.keyboard.tab", 0);
        assert_eq!(s.sel, 1);
        s.key("key.keyboard.tab", 1); // shift
        assert_eq!(s.sel, 0);
    }

    #[test]
    fn click_hits_buttons() {
        let mut s = AboutScreen::new();
        let panel = AboutScreen::panel(SIZE);
        assert_eq!(panel, [220.0, 188.0, 360.0, 220.0]);
        let r = AboutScreen::button_rect(panel, 1);
        assert_eq!(s.click([r[0] + 5.0, r[1] + 5.0], SIZE), ScreenAction::Toast(format!("Link copied: {SOURCE}")));
        assert_eq!(s.click([232.0, 348.0], SIZE), ScreenAction::Toast(format!("Link copied: {HOMEPAGE}")));
        assert_eq!(s.pending_clipboard.as_deref(), Some(HOMEPAGE));
        let back = AboutScreen::button_rect(panel, BACK);
        assert_eq!(s.click([back[0] + 5.0, back[1] + 5.0], SIZE), ScreenAction::Back);
        assert_eq!(s.click([0.0, 0.0], SIZE), ScreenAction::None);
    }

    #[test]
    fn draw_shows_pfp_name_version_and_links() {
        let s = AboutScreen::new();
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert_eq!(d.sprites.len(), 1);
        assert_eq!(d.sprites[0].0, PFP_SPRITE);
        assert_eq!(d.sprites[0].2[2], 64.0); // 64×64 destination
        let texts: Vec<&str> = d.texts.iter().map(|(t, _, _)| t.as_str()).collect();
        assert!(texts.contains(&"Spotlight"));
        assert!(texts.contains(&"Made by Horyzon"));
        assert!(texts.contains(&format!("Version {}", env!("CARGO_PKG_VERSION")).as_str()));
        assert!(texts.contains(&"Personal website"));
        assert!(texts.contains(&"Source repository"));
        assert!(texts.contains(&"Mod homepage"));
        assert!(texts.contains(&"Back"));
    }

    #[test]
    fn missing_sprite_falls_back_to_square() {
        let s = AboutScreen::new();
        let mut d = MockDraw { sprite_missing: true, ..Default::default() };
        s.draw(&mut d, SIZE, [0.0, 0.0], 0);
        let panel = AboutScreen::panel(SIZE);
        assert!(d.fills.iter().any(|(r, _)| *r == [panel[0] + 12.0, panel[1] + 12.0, 64.0, 64.0]));
    }
}
