use super::{button, error_line, in_rect, screen_bg, ScreenAction, TEXT};
use crate::clipboard::{ClipboardHistory, Entry};

pub struct ClipboardHistoryScreen {
    pub entries: Vec<Entry>,
    pub error: Option<String>,
    pub enabled: bool,
    pub pending_clipboard: Option<String>,
    pub pending_clear: bool,
    selected: usize,
    scroll: usize,
    viewport: std::cell::Cell<usize>,
}

impl ClipboardHistoryScreen {
    pub fn new(history: &ClipboardHistory, enabled: bool) -> Self {
        Self { entries: history.entries(enabled).to_vec(), error: if enabled { history.error.clone() } else { None }, enabled, pending_clipboard: None, pending_clear: false, selected: 0, scroll: 0, viewport: std::cell::Cell::new(0) }
    }
    pub fn refresh(&mut self, history: &ClipboardHistory) {
        self.entries = history.entries(self.enabled).to_vec();
        self.error = if self.enabled { history.error.clone() } else { None };
        if !self.enabled { self.pending_clipboard = None; }
        self.selected = self.selected.min(self.visible_entries().len() + 1);
        self.scroll = self.scroll.min(self.content_height().saturating_sub(self.viewport.get()));
    }
    pub fn refresh_enabled(&mut self, history: &ClipboardHistory, enabled: bool) {
        self.enabled = enabled;
        self.refresh(history);
    }
    fn visible_entries(&self) -> &[Entry] {
        if self.enabled { &self.entries } else { &[] }
    }
    fn activate(&mut self) -> ScreenAction {
        if !self.enabled { self.pending_clipboard = None; }
        match self.selected {
            0 => ScreenAction::Back,
            1 => { self.pending_clear = true; ScreenAction::None },
            n => { self.pending_clipboard = self.visible_entries().get(n - 2).map(|e| e.value.clone()); ScreenAction::None }
        }
    }
    pub fn key(&mut self, key: &str, _: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => return ScreenAction::Back,
            "key.keyboard.up" => self.selected = self.selected.saturating_sub(1),
            "key.keyboard.down" | "key.keyboard.tab" => self.selected = (self.selected + 1).min(self.visible_entries().len() + 1),
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => return self.activate(),
            _ => (),
        }
        let y = if self.selected < 2 { 30 } else { 68 + (self.selected - 2) * 38 };
        if y < 26 + self.scroll { self.scroll = y.saturating_sub(26); }
        if y + 20 > self.scroll + self.viewport.get() + 26 { self.scroll = (y + 20).saturating_sub(self.viewport.get() + 26); }
        ScreenAction::None
    }
    pub fn ch(&mut self, _: char) {}
    fn content_height(&self) -> usize { 54 + if self.visible_entries().is_empty() { 14 } else { self.visible_entries().len() * 38 } + if self.error.is_some() { 14 } else { 0 } }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        if mouse[1] < 26.0 || mouse[1] >= size[1] - 20.0 { return ScreenAction::None; }
        let left = ((size[0] - 360.0) / 2.0).max(4.0);
        for i in 0..2 {
            if in_rect(mouse, [left + i as f32 * 180.0, 30.0 - self.scroll as f32, 178.0, 20.0]) { self.selected = i; return self.activate(); }
        }
        let top = 68.0 + if self.error.is_some() { 14.0 } else { 0.0 } - self.scroll as f32;
        for i in 0..self.visible_entries().len() {
            if in_rect(mouse, [left, top + i as f32 * 38.0, 358.0, 20.0]) { self.selected = i + 2; return self.activate(); }
        }
        ScreenAction::None
    }
    pub fn scroll(&mut self, delta: f64) {
        if delta < 0.0 { self.scroll = self.scroll.saturating_add((-delta * 24.0) as usize).min(self.content_height().saturating_sub(self.viewport.get())); }
        else if delta > 0.0 { self.scroll = self.scroll.saturating_sub((delta * 24.0) as usize); }
    }
    pub fn tick(&mut self) {}
    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let left = ((size[0] - 360.0) / 2.0).max(4.0);
        d.text("Spotlight clipboard history", [left, 10.0], TEXT, false);
        self.viewport.set((size[1] - 24.0).max(0.0) as usize);
        let scroll = self.scroll.min(self.content_height().saturating_sub(self.viewport.get())) as f32;
        if d.push_clip([0.0, 26.0, size[0].max(0.0), (size[1] - 46.0).max(0.0)]).is_ok() {
            for (i, label) in ["Back", "Clear history"].iter().enumerate() {
                button(d, [left + i as f32 * 180.0, 30.0 - scroll, 178.0, 20.0], label, mouse, self.selected == i, true);
            }
            let mut y = 54.0 - scroll;
            if let Some(e) = &self.error { d.text(&super::fit(d, e, 360.0), [left, y], TEXT, false); y += 14.0; }
            if self.visible_entries().is_empty() {
                let message = if self.enabled { "No Spotlight copies yet. Copy coordinates, UUIDs, item IDs, or text exports." } else { "History is off. Enable Retain Spotlight clipboard history in Spotlight settings." };
                d.text(&super::fit(d, message, 360.0), [left, y], TEXT, false);
            }
            for (i, entry) in self.visible_entries().iter().enumerate() {
                let text = format!("{} · {}", timestamp(entry.time), entry.value.chars().take(200).collect::<String>());
                d.text(&super::fit(d, &text.replace(['\n', '\r'], " "), 360.0), [left, y], TEXT, false);
                button(d, [left, y + 14.0, 358.0, 20.0], "Copy", mouse, self.selected == i + 2, true);
                y += 38.0;
            }
            let _ = d.pop_clip();
        }
        if let Some(e) = &self.error { error_line(d, size, e); }
    }

}

// Java Instant.toString() renders UTC with optional three-digit milliseconds.
fn timestamp(ms: u64) -> String {
    let seconds = ms / 1000;
    let days = (seconds / 86400) as i64;
    let z = days + 719468;
    let era = z / 146097;
    let doe = z % 146097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = y + i64::from(month <= 2);
    let year = if year > 9999 { format!("+{year}") } else { format!("{year:04}") };
    let clock = seconds % 86400;
    let fraction = if ms % 1000 == 0 { String::new() } else { format!(".{:03}", ms % 1000) };
    format!("{year}-{month:02}-{day:02}T{:02}:{:02}:{:02}{fraction}Z", clock / 3600, clock / 60 % 60, clock % 60)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clipboard_history_disabled_screen_hides_cached_entries() {
        let mut history = ClipboardHistory::default();
        history.entries.push(Entry { value: "private retained text".into(), time: 0 });
        let mut screen = ClipboardHistoryScreen::new(&history, false);
        assert!(screen.entries.is_empty());
        screen.refresh(&history);
        assert!(screen.entries.is_empty());
        screen.selected = 2;
        screen.activate();
        assert!(screen.pending_clipboard.is_none());
        screen.refresh_enabled(&history, true);
        screen.selected = 2;
        screen.activate();
        assert_eq!(screen.pending_clipboard.as_deref(), Some("private retained text"));
        screen.refresh_enabled(&history, false);
        assert!(screen.entries.is_empty());
        assert!(screen.pending_clipboard.is_none());
        assert_eq!(screen.selected, 1);
        // Even a stale public snapshot must not render or copy while disabled.
        screen.entries = history.entries.clone();
        screen.selected = 2;
        screen.activate();
        assert!(screen.pending_clipboard.is_none());
        let mut draw = crate::screens::mock::MockDraw::default();
        screen.draw(&mut draw, [800.0, 600.0], [0.0, 0.0], 0);
        assert!(!draw.texts.iter().any(|(text, _, _)| text.contains("private retained text") || text == "Copy"));
        assert!(draw.texts.iter().any(|(text, _, _)| text.starts_with("History is off.")));
        screen.key("key.keyboard.down", 0);
        assert_eq!(screen.selected, 1);
        screen.click([230.0, 70.0], [800.0, 600.0]);
        assert!(screen.pending_clipboard.is_none());
        screen.selected = 1;
        screen.activate();
        assert!(screen.pending_clear);
    }

    #[test]
    fn refresh_clamps_scroll_after_history_shrinks() {
        let mut history = ClipboardHistory::default();
        for n in 0..20 { history.entries.push(Entry { value: n.to_string(), time: 0 }); }
        let mut screen = ClipboardHistoryScreen::new(&history, true);
        screen.draw(&mut crate::screens::mock::MockDraw::default(), [800.0, 270.0], [0.0, 0.0], 0);
        for _ in 0..20 { screen.scroll(-1.0); }
        history.entries.truncate(1);
        screen.refresh(&history);
        assert_eq!(screen.scroll, 0);
        screen.selected = 2;
        screen.activate();
        assert_eq!(screen.pending_clipboard.as_deref(), Some("0"));
    }

    #[test]
    fn java_instant_timestamps_and_copy_value() {
        assert_eq!(timestamp(0), "1970-01-01T00:00:00Z");
        assert_eq!(timestamp(1_709_251_199_123), "2024-02-29T23:59:59.123Z");
        let mut history = ClipboardHistory::default();
        history.entries.push(Entry { value: "original\ntext".into(), time: 0 });
        let mut screen = ClipboardHistoryScreen::new(&history, true);
        screen.selected = 2;
        screen.activate();
        assert_eq!(screen.pending_clipboard.as_deref(), Some("original\ntext"));
    }
}
