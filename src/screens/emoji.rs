//! Emoji picker from `ui/EmojiScreen.kt`.
//!
//! Coordinator must route input/draw, drain `pending_clipboard` inside the input
//! hook, and use `pending_selection` instead when opened in selection mode.

use crate::fuzzy;
use super::{button, draw_panel, in_rect, panel_rect, screen_bg, ScreenAction, MUTED, TEXT};

const EMOJI: &[(&str, &str)] = &[
    ("double_exclamation_mark", "‼"), ("exclamation_question_mark", "⁉"), ("trade_mark_sign", "™"), ("information_source", "ℹ"),
    ("left_right_arrow", "↔"), ("watch", "⌚"), ("hourglass", "⌛"), ("eject_symbol", "⏏"),
    ("black_right-pointing_double_triangle", "⏩"), ("black_left-pointing_double_triangle", "⏪"), ("black_right-pointing_double_triangle_with_vertical_bar", "⏭"), ("black_left-pointing_double_triangle_with_vertical_bar", "⏮"),
    ("black_right-pointing_triangle_with_double_vertical_bar", "⏯"), ("hourglass_with_flowing_sand", "⏳"), ("double_vertical_bar", "⏸"), ("black_square_for_stop", "⏹"),
    ("black_circle_for_record", "⏺"), ("circled_latin_capital_letter_m", "Ⓜ"), ("black_right-pointing_triangle", "▶"), ("black_left-pointing_triangle", "◀"),
    ("black_sun_with_rays", "☀"), ("cloud", "☁"), ("umbrella", "☂"), ("snowman", "☃"),
    ("comet", "☄"), ("ballot_box_with_check", "☑"), ("umbrella_with_rain_drops", "☔"), ("skull_and_crossbones", "☠"),
    ("peace_symbol", "☮"), ("yin_yang", "☯"), ("white_frowning_face", "☹"), ("white_smiling_face", "☺"),
    ("female_sign", "♀"), ("male_sign", "♂"), ("black_spade_suit", "♠"), ("black_club_suit", "♣"),
    ("black_heart_suit", "♥"), ("black_diamond_suit", "♦"), ("anchor", "⚓"), ("crossed_swords", "⚔"),
    ("alembic", "⚗"), ("warning_sign", "⚠"), ("high_voltage_sign", "⚡"), ("snowman_without_snow", "⛄"),
    ("thunder_cloud_and_rain", "⛈"), ("pick", "⛏"), ("black_scissors", "✂"), ("envelope", "✉"),
    ("heavy_check_mark", "✔"), ("snowflake", "❄"), ("cross_mark", "❌"), ("heavy_heart_exclamation_mark_ornament", "❣"),
    ("heavy_black_heart", "❤"), ("white_medium_star", "⭐"), ("water_wave", "🌊"), ("cloud_with_rain", "🌧"),
    ("meat_on_bone", "🍖"), ("fishing_pole_and_fish", "🎣"), ("bow_and_arrow", "🏹"), ("bell", "🔔"),
    ("fire", "🔥"), ("trident_emblem", "🔱"), ("dagger_knife", "🗡"), ("shield", "🛡"),
    ("test_tube", "🧪"), ("axe", "🪓"), ("bucket", "🪣"),
];

pub struct EmojiScreen {
    query: String,
    results: Vec<usize>,
    selected: usize,
    offset: usize,
    columns: usize,
    rows: usize,
    select_mode: bool,
    pub pending_clipboard: Option<String>,
    pub pending_selection: Option<String>,
}

impl EmojiScreen {
    pub fn new(select_mode: bool) -> Self {
        Self { query: String::new(), results: (0..EMOJI.len()).collect(), selected: 0, offset: 0,
            columns: 1, rows: 1, select_mode, pending_clipboard: None, pending_selection: None }
    }

    fn refresh(&mut self) {
        let names: Vec<String> = EMOJI.iter().map(|(name, _)| name.replace('_', " ")).collect();
        let names: Vec<&str> = names.iter().map(String::as_str).collect();
        self.results = fuzzy::rank(&self.query, &names).into_iter().map(|(i, _)| i).collect();
        self.selected = 0;
        self.offset = 0;
    }

    fn move_by(&mut self, step: isize, cycle: bool) {
        if self.results.is_empty() { return; }
        let len = self.results.len() as isize;
        let next = self.selected as isize + step;
        self.selected = if cycle { next.rem_euclid(len) } else { next.clamp(0, len - 1) } as usize;
        if self.selected < self.offset { self.offset = self.selected / self.columns * self.columns; }
        if self.selected >= self.offset + self.columns * self.rows {
            self.offset = (self.selected / self.columns + 1 - self.rows) * self.columns;
        }
    }

    fn activate(&mut self) -> ScreenAction {
        let Some(&i) = self.results.get(self.selected) else { return ScreenAction::None; };
        let emoji = EMOJI[i].1.to_owned();
        if self.select_mode {
            self.pending_selection = Some(emoji);
            ScreenAction::Back
        } else {
            self.pending_clipboard = Some(emoji.clone());
            ScreenAction::Toast(format!("Copied {emoji} to clipboard"))
        }
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => return ScreenAction::Back,
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if modifiers & 4 == 0 => return self.activate(),
            "key.keyboard.backspace" => { self.query.pop(); self.refresh(); }
            "key.keyboard.up" if modifiers & (2 | 4 | 8) == 0 => self.move_by(-(self.columns as isize), false),
            "key.keyboard.down" if modifiers & (2 | 4 | 8) == 0 => self.move_by(self.columns as isize, false),
            "key.keyboard.left" if modifiers & (2 | 4 | 8) == 0 => self.move_by(-1, false),
            "key.keyboard.right" if modifiers & (2 | 4 | 8) == 0 => self.move_by(1, false),
            "key.keyboard.tab" if modifiers & (2 | 4 | 8) == 0 => self.move_by(if modifiers & 1 != 0 { -1 } else { 1 }, true),
            _ => {}
        }
        ScreenAction::None
    }

    pub fn ch(&mut self, c: char) {
        if !c.is_control() && self.query.encode_utf16().count() + c.len_utf16() <= 128 { self.query.push(c); self.refresh(); }
    }

    fn layout(&mut self, size: [f32; 2]) -> [f32; 4] {
        let panel = panel_rect(size, 440.0, 320.0);
        self.columns = (((panel[2] - 24.0) / 88.0) as usize).max(1);
        self.rows = (((panel[3] - 106.0) / 42.0) as usize).max(1);
        self.offset = (self.offset / self.columns * self.columns).min(self.max_offset());
        panel
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let [x, y, w, h] = self.layout(size);
        if in_rect(mouse, [x + 12.0, y + h - 32.0, w - 24.0, 20.0]) { return ScreenAction::Back; }
        let cell = (w - 24.0) / self.columns as f32;
        for n in 0..self.columns * self.rows {
            let rect = [x + 12.0 + (n % self.columns) as f32 * cell, y + 44.0 + (n / self.columns) as f32 * 42.0, cell - 4.0, 36.0];
            if self.offset + n < self.results.len() && in_rect(mouse, rect) {
                self.selected = self.offset + n;
                return self.activate();
            }
        }
        ScreenAction::None
    }

    fn max_offset(&self) -> usize {
        self.results.len().div_ceil(self.columns).saturating_sub(self.rows) * self.columns
    }

    pub fn scroll(&mut self, delta: f64) {
        if delta > 0.0 { self.offset = self.offset.saturating_sub(self.columns); }
        else if delta < 0.0 { self.offset = self.offset.saturating_add(self.columns).min(self.max_offset()); }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&mut self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = self.layout(size);
        draw_panel(d, panel);
        let [x, y, w, h] = panel;
        super::locations::input(d, [x + 12.0, y + 12.0, w - 24.0, 20.0], &self.query, true, _now_ms);
        if self.query.is_empty() {
            d.text(&super::fit(d, "Search emoji names", (w - 32.0).max(0.0)), [x + 16.0, y + 16.0], MUTED, false);
        }
        let cell = (w - 24.0) / self.columns as f32;
        for (n, &index) in self.results.iter().skip(self.offset).take(self.columns * self.rows).enumerate() {
            let rect = [x + 12.0 + (n % self.columns) as f32 * cell, y + 44.0 + (n / self.columns) as f32 * 42.0, cell - 4.0, 36.0];
            button(d, rect, "", mouse, self.offset + n == self.selected, true);
            let glyph = EMOJI[index].1;
            d.text(glyph, [rect[0] + (rect[2] - d.text_width(glyph)) / 2.0, rect[1] + 3.0], TEXT, false);
            let name = format!("{}{}", if self.offset + n == self.selected { "• " } else { "" }, EMOJI[index].0.replace('_', " "));
            let name = super::fit(d, &name, (rect[2] - 6.0).max(0.0));
            d.text(&name, [rect[0] + (rect[2] - d.text_width(&name)) / 2.0, rect[1] + 24.0], MUTED, false);
        }
        if self.results.is_empty() { d.text("No matching emoji", [x + 12.0, y + 52.0], MUTED, false); }
        let hint = super::fit(d, "↑↓←→ Select · Enter Copy · Scroll Browse", (w - 24.0).max(0.0));
        d.text(&hint, [x + (w - d.text_width(&hint)) / 2.0, y + h - 48.0], MUTED, false);
        button(d, [x + 12.0, y + h - 32.0, w - 24.0, 20.0], "Back", mouse, false, true);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    #[test]
    fn search_copy_select_and_empty() {
        let mut s = EmojiScreen::new(false);
        for c in "fire".chars() { s.ch(c); }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Toast("Copied 🔥 to clipboard".into()));
        assert_eq!(s.pending_clipboard.as_deref(), Some("🔥"));
        for c in "zzzzzz".chars() { s.ch(c); }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        let mut select = EmojiScreen::new(true);
        assert_eq!(select.key("key.keyboard.enter", 0), ScreenAction::Back);
        assert_eq!(select.pending_selection.as_deref(), Some("‼"));
        assert!(select.pending_clipboard.is_none());
    }

    #[test]
    fn search_limit_counts_utf16_units() {
        let mut s = EmojiScreen::new(false);
        for _ in 0..127 { s.ch('a'); }
        s.ch('🔥');
        assert_eq!(s.query.len(), 127);
        s.ch('b');
        assert_eq!(s.query.len(), 128);
    }

    #[test]
    fn modified_navigation_does_not_change_selection() {
        let mut s = EmojiScreen::new(false);
        s.layout([800.0, 600.0]);
        for modifier in [2, 4, 8] {
            for key in ["key.keyboard.up", "key.keyboard.down", "key.keyboard.left", "key.keyboard.right", "key.keyboard.tab"] {
                s.key(key, modifier);
                assert_eq!(s.selected, 0, "{key} modifier {modifier}");
            }
        }
        s.key("key.keyboard.right", 0);
        assert_eq!(s.selected, 1);
    }

    #[test]
    fn scroll_browses_without_changing_selection() {
        let mut s = EmojiScreen::new(false);
        let size = [800.0, 600.0];
        s.layout(size);
        s.scroll(-1.0);
        assert_eq!(s.offset, s.columns);
        assert_eq!(s.selected, 0);
        s.layout(size);
        assert_eq!(s.offset, s.columns);
        for _ in 0..100 { s.scroll(-1.0); }
        assert_eq!(s.offset, s.max_offset());
        s.key("key.keyboard.right", 0);
        assert_eq!(s.selected, 1);
        assert_eq!(s.offset, 0);
        s.scroll(1.0);
        assert_eq!(s.offset, 0);
        s.scroll(-1.0);
        s.ch('z');
        assert_eq!(s.offset, 0);
    }

    #[test]
    fn layout_navigation_and_click() {
        let mut s = EmojiScreen::new(false);
        let mut d = MockDraw::default();
        let size = [800.0, 600.0];
        s.draw(&mut d, size, [0.0, 0.0], 0);
        s.key("key.keyboard.tab", 1);
        assert_eq!(s.selected, EMOJI.len() - 1);
        assert!(s.offset > 0);
        let panel = panel_rect(size, 440.0, 320.0);
        assert_eq!(s.click([panel[0] + 13.0, panel[1] + panel[3] - 31.0], size), ScreenAction::Back);
    }
}
