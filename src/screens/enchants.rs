//! Enchantments screen — ui/EnchantsMenuScreen.kt port.
//!
//! DEVIATION: no ItemStack component codec in this SDK pin → the Kotlin
//! Creative `CustomEnchantments.apply/remove/duplicateToBook` packet path is
//! replaced by the vanilla `/enchant @s <id> <level>` command via
//! `ScreenAction::Send`. The server enforces permission, item support and its
//! own level cap. Levels are capped at the registry max (not Kotlin's 1..255).
//! Support badges and held-item enchantments are not shown.

use crate::fuzzy;
use crate::world;

use super::{button, button_row, draw_panel, error_line, fit, in_rect, panel_rect, screen_bg, title, List, Row, ScreenAction, ACCENT, BTN, MUTED, TEXT};

use mod_api::EnchantmentInfo;

fn label(id: &str) -> String {
    let path = id.split(':').nth(1).unwrap_or(id).replace('_', " ");
    let mut c = path.chars();
    match c.next() {
        Some(f) => f.to_uppercase().collect::<String>() + c.as_str(),
        None => path,
    }
}

fn entry_label(entry: &EnchantmentInfo) -> String {
    let description = entry.description.plain();
    if description.is_empty() || description.starts_with("enchantment.") {
        label(&entry.id)
    } else {
        description
    }
}

/// ASCII digits, 1..=max (vanilla cap). Kotlin parseLevel allowed 1..255.
fn parse_level(text: &str, max: u32) -> Option<u32> {
    if text.is_empty() || !text.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let v: u32 = text.parse().ok()?;
    (1..=max).contains(&v).then_some(v)
}

const PANEL_W: f32 = 520.0;
const PANEL_H: f32 = 340.0;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Focus {
    Search,
    List,
    Level,
    Max,
    Add,
    Back,
}

pub struct EnchantsScreen {
    in_world: bool,
    catalog: Vec<EnchantmentInfo>,
    query: String,
    level: String,
    focus: Focus,
    list: List,
    results: Vec<usize>,
    chosen: bool,
    error: Option<String>,
}

impl EnchantsScreen {
    pub fn new(snap: &world::Snapshot, catalog: Vec<EnchantmentInfo>) -> Self {
        let mut s = EnchantsScreen {
            in_world: snap.in_world,
            catalog: Vec::new(),
            query: String::new(),
            level: "1".into(),
            focus: Focus::Search,
            list: List::new(Vec::new()),
            results: Vec::new(),
            chosen: false,
            error: None,
        };
        s.sync(snap.in_world, catalog);
        s
    }

    pub fn sync(&mut self, in_world: bool, mut catalog: Vec<EnchantmentInfo>) {
        self.in_world = in_world;
        catalog.sort_by(|a, b| a.id.cmp(&b.id));
        if self.catalog.len() == catalog.len() && self.catalog.iter().zip(&catalog).all(|(a,b)| a.id == b.id && a.max_level == b.max_level && a.curse == b.curse && a.description == b.description) { return; }
        let selected = self.selected().map(|i| self.catalog[i].id.clone());
        self.catalog = catalog;
        self.rebuild();
        if let Some(id) = selected {
            if let Some(pos) = self.results.iter().position(|&i| self.catalog[i].id == id) {
                self.list.sel = pos;
            } else {
                self.list.sel = self.results.len();
                self.chosen = false;
            }
        }
    }

    fn rebuild(&mut self) {
        let labels: Vec<String> = self.catalog.iter().map(|entry| format!("{} {}", entry_label(entry), entry.id)).collect();
        let refs: Vec<&str> = labels.iter().map(String::as_str).collect();
        self.results = fuzzy::rank(&self.query, &refs).into_iter().map(|(i, _)| i).collect();
        let rows = self
            .results
            .iter()
            .map(|&i| {
                let entry = &self.catalog[i];
                Row::Buttons(vec![format!("{} · {} · max {}{}", entry_label(entry), entry.id, entry.max_level, if entry.curse { " · curse" } else { "" })])
            })
            .collect();
        self.list.set_rows(rows);
    }

    fn selected(&self) -> Option<usize> {
        self.results.get(self.list.sel).copied()
    }

    fn fail(&mut self, msg: &str) -> ScreenAction {
        self.error = Some(msg.to_string());
        ScreenAction::None
    }

    fn add(&mut self) -> ScreenAction {
        if !self.in_world {
            return ScreenAction::Toast("Join a world first".into());
        }
        let Some(idx) = self.selected().filter(|_| self.chosen) else {
            return self.fail("Choose an enchantment");
        };
        let max = self.catalog[idx].max_level;
        let Some(level) = parse_level(&self.level, max) else {
            return self.fail(&format!("Level must be an ASCII integer from 1 to {max}"));
        };
        self.error = None;
        ScreenAction::Send(format!("/enchant @s {} {level}", self.catalog[idx].id))
    }

    fn set_max(&mut self) -> ScreenAction {
        if let Some(idx) = self.selected() {
            self.level = self.catalog[idx].max_level.to_string();
        }
        ScreenAction::None
    }

    fn activate(&mut self) -> ScreenAction {
        match self.focus {
            Focus::Search => {
                self.focus = Focus::List;
                ScreenAction::None
            }
            Focus::List => {
                self.chosen = self.selected().is_some();
                self.focus = Focus::Level;
                ScreenAction::None
            }
            Focus::Level | Focus::Add => self.add(),
            Focus::Max => self.set_max(),
            Focus::Back => ScreenAction::Back,
        }
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let ctrl = modifiers & 2 != 0;
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if ctrl => self.add(),
            "key.keyboard.tab" => {
                self.focus = match self.focus {
                    Focus::Search => Focus::List,
                    Focus::List => Focus::Level,
                    Focus::Level => Focus::Max,
                    Focus::Max => Focus::Add,
                    Focus::Add => Focus::Back,
                    Focus::Back => Focus::Search,
                };
                ScreenAction::None
            }
            "key.keyboard.up" | "key.keyboard.down" => {
                if self.focus == Focus::List {
                    let before = self.list.sel;
                    let _ = self.list.key(key);
                    if self.list.sel != before { self.chosen = false; }
                } else {
                    let down = key == "key.keyboard.down";
                    self.focus = match (self.focus, down) {
                        (Focus::Search, true) => Focus::List,
                        (Focus::List, true) => Focus::Level,
                        (Focus::Level, true) => Focus::Max,
                        (Focus::Max, true) => Focus::Add,
                        (Focus::Add, true) => Focus::Back,
                        (Focus::Back, true) => Focus::Search,
                        (Focus::Search, false) => Focus::Back,
                        (Focus::List, false) => Focus::Search,
                        (Focus::Level, false) => Focus::List,
                        (Focus::Max, false) => Focus::Level,
                        (Focus::Add, false) => Focus::Max,
                        (Focus::Back, false) => Focus::Add,
                    };
                }
                ScreenAction::None
            }
            "key.keyboard.page.up" | "key.keyboard.page.down" | "key.keyboard.home" | "key.keyboard.end"
                if self.focus == Focus::List =>
            {
                let before = self.list.sel;
                let _ = self.list.key(key);
                if self.list.sel != before { self.chosen = false; }
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => self.activate(),
            "key.keyboard.backspace" => {
                match self.focus {
                    Focus::Search => {
                        if self.query.pop().is_some() {
                            self.list.scroll = 0;
                            self.chosen = false;
                            self.rebuild();
                        }
                    }
                    Focus::Level => {
                        self.level.pop();
                    }
                    _ => {}
                }
                ScreenAction::None
            }
            _ => ScreenAction::None,
        }
    }

    pub fn ch(&mut self, c: char) {
        if c.is_control() {
            return;
        }
        match self.focus {
            Focus::Search if self.query.encode_utf16().count() + c.len_utf16() <= 256 => {
                self.query.push(c);
                self.list.scroll = 0;
                self.chosen = false;
                self.rebuild();
            }
            Focus::Level if c.is_ascii_digit() && self.level.len() < 10 => self.level.push(c),
            _ => {}
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = panel_rect(size, PANEL_W, PANEL_H);
        if in_rect(mouse, search_field(panel)) {
            self.focus = Focus::Search;
            return ScreenAction::None;
        }
        if self.list.click(mouse, list_rect(panel)).is_some() {
            self.chosen = true;
            self.focus = Focus::Level;
            return ScreenAction::None;
        }
        let (level_r, max_r) = level_row(panel);
        if in_rect(mouse, level_r) {
            self.focus = Focus::Level;
            return ScreenAction::None;
        }
        if in_rect(mouse, max_r) {
            self.focus = Focus::Max;
            return self.set_max();
        }
        let (add_r, back_r) = bottom_row(panel);
        if in_rect(mouse, add_r) {
            self.focus = Focus::Add;
            return self.add();
        }
        if in_rect(mouse, back_r) {
            return ScreenAction::Back;
        }
        ScreenAction::None
    }

    pub fn scroll(&mut self, delta: f64) {
        let before = self.list.sel;
        self.list.scroll(delta);
        if self.list.sel != before { self.chosen = false; }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = panel_rect(size, PANEL_W, PANEL_H);
        draw_panel(d, panel);
        title(d, panel, "Enchantments");
        // Search field.
        let sr = search_field(panel);
        d.fill(sr, BTN);
        if self.focus == Focus::Search {
            d.fill([sr[0], sr[1], sr[2], 1.0], ACCENT);
        }
        let shown = fit(d, &format!("Search: {}", self.query), sr[2] - 10.0);
        d.text(&shown, [sr[0] + 5.0, sr[1] + 6.0], TEXT, false);
        if self.focus == Focus::Search && now_ms / 500 % 2 == 0 {
            let cx = sr[0] + 5.0 + d.text_width(&shown);
            d.fill([cx, sr[1] + 4.0, 1.0, 12.0], TEXT);
        }
        self.list.draw(d, list_rect(panel), mouse);
        let (level_r, max_r) = level_row(panel);
        d.fill(level_r, BTN);
        if self.focus == Focus::Level {
            d.fill([level_r[0], level_r[1], level_r[2], 1.0], ACCENT);
        }
        let lt = fit(d, &format!("Level: {}", self.level), level_r[2] - 10.0);
        d.text(&lt, [level_r[0] + 5.0, level_r[1] + 6.0], TEXT, false);
        button(d, max_r, "Max", mouse, self.focus == Focus::Max, self.selected().is_some());
        let hint = self
            .selected()
            .map(|i| format!("{} · max {}", entry_label(&self.catalog[i]), self.catalog[i].max_level))
            .unwrap_or_else(|| "No matching enchantments".into());
        let hint = fit(d, &hint, panel[2] - (max_r[0] - panel[0]) - max_r[2] - 16.0);
        d.text(&hint, [max_r[0] + max_r[2] + 8.0, level_r[1] + 6.0], MUTED, false);
        let (add_r, back_r) = bottom_row(panel);
        button(d, add_r, "Add (/enchant)", mouse, self.focus == Focus::Add, self.in_world && self.chosen && self.selected().is_some() && self.selected().is_some_and(|i| parse_level(&self.level, self.catalog[i].max_level).is_some()));
        button(d, back_r, "Back", mouse, self.focus == Focus::Back, true);
        if let Some(e) = &self.error {
            error_line(d, size, e);
        }
    }
}

// --- layout -------------------------------------------------------------------

fn search_field(panel: [f32; 4]) -> [f32; 4] {
    [panel[0] + 8.0, panel[1] + 26.0, panel[2] - 16.0, 20.0]
}
fn list_rect(panel: [f32; 4]) -> [f32; 4] {
    [panel[0] + 4.0, panel[1] + 50.0, panel[2] - 8.0, 210.0]
}
fn level_row(panel: [f32; 4]) -> ([f32; 4], [f32; 4]) {
    let width = (panel[2] - 16.0).max(0.0);
    let level_width = 110.0_f32.min((width - 4.0).max(0.0) / 2.0);
    let max_width = 70.0_f32.min((width - level_width - 4.0).max(0.0));
    ([panel[0] + 8.0, panel[1] + 270.0, level_width, 20.0], [panel[0] + 8.0 + level_width + 4.0, panel[1] + 270.0, max_width, 20.0])
}
fn bottom_row(panel: [f32; 4]) -> ([f32; 4], [f32; 4]) {
    let r = [panel[0] + 8.0, panel[1] + 302.0, panel[2] - 16.0, 20.0];
    (button_row(r, 2, 0), button_row(r, 2, 1))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn catalog() -> Vec<EnchantmentInfo> {
        vec![EnchantmentInfo::new("minecraft:sharpness".into(), 5, 1, 1, false, mod_api::Text::literal("Sharpness")), EnchantmentInfo::new("custom:glow".into(), 300, 1, 1, false, mod_api::Text::literal("Glow"))]
    }

    fn screen() -> EnchantsScreen {
        EnchantsScreen::new(&world::Snapshot { in_world: true, ..Default::default() }, catalog())
    }

    fn select(s: &mut EnchantsScreen, id: &str) {
        let idx = s.catalog.iter().position(|entry| entry.id == id).unwrap();
        s.list.sel = s.results.iter().position(|&r| r == idx).unwrap();
        s.chosen = true;
    }

    #[test]
    fn level_cap_is_vanilla_max() {
        assert_eq!(parse_level("5", 5), Some(5));
        assert_eq!(parse_level("6", 5), None);
        assert_eq!(parse_level("255", 5), None); // Kotlin 1..255 dropped
        assert_eq!(parse_level("0", 5), None);
        assert_eq!(parse_level("", 5), None);
        assert_eq!(parse_level("1x", 5), None);
        assert_eq!(parse_level("1", 1), Some(1));
        assert_eq!(parse_level("2", 1), None);
    }

    #[test]
    fn add_sends_vanilla_enchant() {
        let mut s = screen();
        select(&mut s, "minecraft:sharpness");
        s.level = "3".into();
        assert_eq!(s.add(), ScreenAction::Send("/enchant @s minecraft:sharpness 3".into()));
        s.level = "6".into();
        assert!(matches!(s.add(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Level must be an ASCII integer from 1 to 5"));
        s.set_max();
        assert_eq!(s.level, "5");
        assert_eq!(s.add(), ScreenAction::Send("/enchant @s minecraft:sharpness 5".into()));
    }

    #[test]
    fn world_gate_and_no_selection() {
        let mut s = EnchantsScreen::new(&world::Snapshot::default(), catalog());
        assert_eq!(s.add(), ScreenAction::Toast("Join a world first".into()));
        let mut s = screen();
        s.query = "zzzznomatch".into();
        s.rebuild();
        assert!(s.results.is_empty());
        assert!(matches!(s.add(), ScreenAction::None));
        assert_eq!(s.error.as_deref(), Some("Choose an enchantment"));
    }

    #[test]
    fn fuzzy_search_filters_catalog() {
        let mut s = screen();
        assert_eq!(s.results.len(), s.catalog.len());
        for c in "sharp".chars() {
            s.focus = Focus::Search;
            s.ch(c);
        }
        assert!(s.results.iter().any(|&i| s.catalog[i].id == "minecraft:sharpness"));
        assert!(s.results.len() < s.catalog.len());
    }

    #[test]
    fn search_resets_scroll_and_level_controls_fit_narrow_panel() {
        let mut s = screen();
        s.list.scroll = 20;
        s.ch('s');
        assert_eq!(s.list.scroll, 0);
        s.list.scroll = 1;
        s.key("key.keyboard.backspace", 0);
        assert_eq!(s.list.scroll, 0);
        let panel = panel_rect([180.0, 600.0], PANEL_W, PANEL_H);
        let (level, max) = level_row(panel);
        assert!(level[0] + level[2] <= max[0]);
        assert!(max[0] + max[2] <= panel[0] + panel[2]);
    }

    #[test]
    fn registry_reload_preserves_selection_and_uses_new_limits() {
        let mut s = screen();
        select(&mut s, "custom:glow");
        s.set_max();
        assert_eq!(s.add(), ScreenAction::Send("/enchant @s custom:glow 300".into()));
        s.sync(true, vec![EnchantmentInfo::new("custom:glow".into(), 7, 1, 1, false, mod_api::Text::literal("Glow")), EnchantmentInfo::new("a:other".into(), 1, 1, 1, false, mod_api::Text::literal("Other"))]);
        assert_eq!(s.catalog[s.selected().unwrap()].id, "custom:glow");
        assert_eq!(s.add(), ScreenAction::None);
        s.set_max();
        assert_eq!(s.add(), ScreenAction::Send("/enchant @s custom:glow 7".into()));
        s.sync(true, vec![EnchantmentInfo::new("a:other".into(), 1, 1, 1, false, mod_api::Text::literal("Other"))]);
        assert_eq!(s.selected(), None);
        assert_eq!(s.add(), ScreenAction::None);
        s.sync(true, Vec::new());
        assert_eq!(s.selected(), None);
        s.sync(false, catalog());
        assert_eq!(s.add(), ScreenAction::Toast("Join a world first".into()));
    }

    #[test]
    fn clicking_catalog_row_focuses_level() {
        let mut s = screen();
        let rect = list_rect(panel_rect(SIZE, PANEL_W, PANEL_H));
        s.click([rect[0] + 10.0, rect[1] + super::super::CONTENT_TOP + 5.0], SIZE);
        assert_eq!(s.focus, Focus::Level);
    }

    #[test]
    fn explicit_selection_required_after_search_and_navigation() {
        let mut s = screen();
        assert_eq!(s.add(), ScreenAction::None);
        select(&mut s, "minecraft:sharpness");
        assert!(matches!(s.add(), ScreenAction::Send(_)));
        s.focus = Focus::Search;
        s.ch('s');
        assert_eq!(s.add(), ScreenAction::None);
        s.focus = Focus::List;
        s.activate();
        assert!(matches!(s.add(), ScreenAction::Send(_)));
        s.focus = Focus::Search;
        s.key("key.keyboard.backspace", 0);
        s.focus = Focus::List;
        s.key("key.keyboard.home", 0);
        s.activate();
        s.focus = Focus::List;
        s.key("key.keyboard.down", 0);
        assert_eq!(s.add(), ScreenAction::None);
    }

    #[test]
    fn catalog_uses_description_and_marks_curses() {
        let entry = EnchantmentInfo::new("example:odd_name".into(), 1, 1, 1, true, mod_api::Text::literal("Binding Curse"));
        let mut s = EnchantsScreen::new(&world::Snapshot::default(), vec![entry]);
        assert_eq!(entry_label(&s.catalog[0]), "Binding Curse");
        assert!(matches!(&s.list.rows[0], Row::Buttons(labels) if labels[0].contains("curse")));
        for c in "binding".chars() { s.ch(c); }
        assert_eq!(s.results.len(), 1);
    }

    #[test]
    fn navigation_and_draw() {
        let mut s = screen();
        s.focus = Focus::Search;
        s.key("key.keyboard.tab", 0);
        assert_eq!(s.focus, Focus::List);
        s.key("key.keyboard.down", 0);
        assert_eq!(s.list.sel, 1);
        s.key("key.keyboard.tab", 0);
        assert_eq!(s.focus, Focus::Level);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Enchantments"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "Add (/enchant)"));
        assert_eq!(d.clip_depth, 0);
    }
}
