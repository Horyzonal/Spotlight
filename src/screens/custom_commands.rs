use crate::custom_commands::BundleInfo;
use super::{button, in_rect, screen_bg, ScreenAction, ACCENT, MUTED, TEXT};

pub enum Operation { Enable(String, bool), Remove(String) }
pub struct CustomCommandsScreen {
    bundles: Vec<BundleInfo>,
    query: String,
    selected: usize,
    offset: usize,
    count: std::cell::Cell<usize>,
    pub pending: Option<Operation>,
    confirm: Option<String>,
}
impl CustomCommandsScreen {
    pub fn new(bundles: Vec<BundleInfo>) -> Self {
        Self { bundles, query: String::new(), selected: 0, offset: 0, count: std::cell::Cell::new(1), pending: None, confirm: None }
    }
    pub fn refresh(&mut self, bundles: Vec<BundleInfo>) {
        if self.bundles != bundles { self.confirm = None; self.bundles = bundles; self.clamp(); }
    }
    fn results(&self) -> Vec<usize> {
        let q = self.query.trim().to_lowercase();
        self.bundles.iter().enumerate().filter(|(_, b)| q.is_empty() || b.name.to_lowercase().contains(&q) || b.source.to_lowercase().contains(&q)).map(|(i, _)| i).collect()
    }
    fn clamp(&mut self) {
        self.selected = self.selected.min(self.results().len().saturating_sub(1));
        self.offset = self.offset.min(self.selected).max((self.selected + 1).saturating_sub(self.count.get().max(1)));
    }
    fn toggle(&mut self) {
        if let Some(&i) = self.results().get(self.selected) {
            let b = &self.bundles[i];
                        if b.enabled || b.error.is_none() { self.pending = Some(Operation::Enable(b.source.clone(), !b.enabled)); }
        }
    }
    fn remove(&mut self) {
        if let Some(&i) = self.results().get(self.selected) { self.confirm = Some(self.bundles[i].source.clone()); }
    }
    fn confirm_remove(&mut self) {
        if let Some(source) = self.confirm.take() { self.pending = Some(Operation::Remove(source)); }
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        if self.confirm.is_some() {
            match key {
                "key.keyboard.escape" => self.confirm = None,
                "key.keyboard.enter" | "key.keyboard.keypad.enter" if modifiers & 2 != 0 && modifiers & 5 == 0 => self.confirm_remove(),
                _ => {}
            }
            return ScreenAction::None;
        }
        if key == "key.keyboard.escape" || (modifiers & 2 != 0 && key == "key.keyboard.w") { return ScreenAction::Back; }
        if modifiers & 2 != 0 && modifiers & 4 == 0 {
            match key { "key.keyboard.t" => self.toggle(), "key.keyboard.d" if modifiers & 1 != 0 => self.remove(), _ => {} }
        } else {
            match key {
                "key.keyboard.up" => self.selected = self.selected.saturating_sub(1),
                "key.keyboard.down" => self.selected = self.selected.saturating_add(1),
                "key.keyboard.enter" | "key.keyboard.keypad.enter" => self.toggle(),
                "key.keyboard.backspace" => { self.query.pop(); self.selected = 0; self.offset = 0; },
                _ => {}
            }
        }
        self.clamp(); ScreenAction::None
    }
    pub fn ch(&mut self, c: char) { if self.confirm.is_none() && !c.is_control() && self.query.encode_utf16().count() + c.len_utf16() <= 256 { self.query.push(c); self.selected = 0; self.offset = 0; } }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        if self.confirm.is_some() {
            let row = super::locations::confirm_row(size);
            if in_rect(mouse, super::button_row(row, 2, 0)) { self.confirm = None; }
            else if in_rect(mouse, super::button_row(row, 2, 1)) { self.confirm_remove(); }
            return ScreenAction::None;
        }
        let width = (size[0] - 24.0).max(1.0).min(560.0); let left = (size[0] - width) / 2.0;
        self.count.set(((size[1] - 180.0) / 26.0).floor().clamp(1.0, 12.0) as usize); self.clamp();
        for row in 0..self.count.get().min(self.results().len().saturating_sub(self.offset)) {
            if in_rect(mouse, [left, 72.0 + row as f32 * 26.0, width, 20.0]) { self.selected = self.offset + row; return ScreenAction::None; }
        }
        let row = [left, size[1]-94.0, width, 20.0];
        for i in 0..4 { if in_rect(mouse, super::button_row(row, 4, i)) { match i { 0 => self.toggle(), 1 => {}, 2 => self.remove(), _ => return ScreenAction::Back }; } }
        ScreenAction::None
    }
    pub fn scroll(&mut self, delta: f64) { if delta > 0.0 { self.selected = self.selected.saturating_sub(1); } else if delta < 0.0 { self.selected = self.selected.saturating_add(1); } self.clamp(); }
    pub fn tick(&mut self) {}
    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let width = (size[0] - 24.0).max(1.0).min(560.0); let left = (size[0] - width) / 2.0;
        let count = ((size[1] - 180.0) / 26.0).floor().clamp(1.0, 12.0) as usize; self.count.set(count);
        d.text("Custom Commands · config/spotlight/commands", [left, 20.0], TEXT, false);
        super::locations::input(d, [left, 44.0, width, 20.0], &self.query, true, now);
        let results = self.results();
        let offset = self.offset.min(self.selected).max((self.selected + 1).saturating_sub(count));
        if results.is_empty() { d.text(&super::fit(d, "No bundles. Drop .json files in config/spotlight/commands/ — they hot-reload.", width), [left, 76.0], MUTED, false); }
        for (row, &i) in results.iter().skip(offset).take(count).enumerate() {
            let b = &self.bundles[i];
            button(d, [left, 72.0 + row as f32 * 26.0, width, 20.0], &format!("{} · {} commands · {}", b.name, b.commands.len(), if b.enabled { "Enabled" } else { "Disabled" }), mouse, offset + row == self.selected, true);
        }
        let chosen = results.get(self.selected).map(|&i| &self.bundles[i]);
        if let Some(b) = chosen {
            d.text(&super::fit(d, &format!("Target: {} · {}", b.name, if b.enabled { "Enabled" } else { "Disabled" }), width), [left, size[1]-128.0], ACCENT, false);
            let detail = if b.commands.is_empty() { b.error.clone().unwrap_or_else(|| "No commands".into()) } else { b.commands.iter().map(|c| c.name.as_str()).collect::<Vec<_>>().join(", ") };
            d.text(&super::fit(d, &detail, width), [left, size[1]-112.0], MUTED, false);
        }
        let row = [left, size[1]-94.0, width, 20.0];
        for (i, label) in [if chosen.is_some_and(|b| b.enabled) { "Disable · Ctrl+T" } else { "Enable · Ctrl+T" }, "Auto reload", "Remove… · Ctrl+Shift+D", "Back · Esc"].iter().enumerate() { button(d, super::button_row(row, 4, i), label, mouse, false, i == 3 || (i == 2 && chosen.is_some()) || (i == 0 && chosen.is_some_and(|b| b.enabled || b.error.is_none()))); }
        if let Some(source) = &self.confirm {
            let row = super::locations::confirm_row(size);
            super::draw_panel(d, [row[0]-10.0, row[1]-72.0, row[2]+20.0, 120.0]);
            d.text("Remove bundle?", [row[0], row[1]-62.0], TEXT, false);
            d.text(&super::fit(d, &format!("Deletes {source}.json. This cannot be undone."), row[2]), [row[0], row[1]-42.0], TEXT, false);
            for (i, label) in ["Cancel", "Delete"].iter().enumerate() { button(d, super::button_row(row, 2, i), label, mouse, i == 0, true); }
            d.text("Ctrl+Enter Delete · Esc Cancel", [row[0], row[1]+24.0], MUTED, false);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn changed_bundle_cancels_confirmation_and_bad_bundle_cannot_enable() {
        let mut bundle = BundleInfo { source: "one".into(), name: "First".into(), commands: vec![], enabled: false, error: None };
        let mut s = CustomCommandsScreen::new(vec![bundle.clone()]);
        s.key("key.keyboard.d", 3);
        bundle.error = Some("Invalid JSON".into());
        s.refresh(vec![bundle]);
        assert!(s.confirm.is_none());
        s.key("key.keyboard.enter", 0);
        assert!(s.pending.is_none());
    }

    #[test]
    fn search_toggle_and_confirm_removal() {
        let mut s = CustomCommandsScreen::new(vec![BundleInfo { source: "one".into(), name: "First".into(), commands: vec![], enabled: true, error: None }]);
        for c in "first".chars() { s.ch(c); }
        s.key("key.keyboard.enter", 0);
        assert!(matches!(s.pending.take(), Some(Operation::Enable(ref source, false)) if source == "one"));
        s.key("key.keyboard.d", 3);
        s.key("key.keyboard.escape", 0);
        assert!(s.pending.is_none());
        s.key("key.keyboard.d", 3);
        s.key("key.keyboard.enter", 2);
        assert!(matches!(s.pending, Some(Operation::Remove(ref source)) if source == "one"));
    }
}
