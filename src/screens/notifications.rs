//! Session notification history, newest first.
use super::{button, in_rect, screen_bg, ScreenAction, TEXT};
use crate::toast::{notification_age, wrap, Toast};
use std::cell::Cell;

pub struct NotificationsScreen {
    history: Vec<Toast>,
    scroll: usize,
    content_height: Cell<usize>,
    viewport: Cell<usize>,
}
impl NotificationsScreen {
    pub fn new(history: Vec<Toast>) -> Self { Self { history, scroll: 0, content_height: Cell::new(0), viewport: Cell::new(0) } }
    pub fn refresh(&mut self, history: Vec<Toast>) { self.history = history; self.scroll = self.scroll.min(self.content_height.get().saturating_sub(self.viewport.get())); }
    pub fn key(&mut self, key: &str, _: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" | "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => ScreenAction::Back,
            "key.keyboard.down" => { self.scroll(-1.0); ScreenAction::None },
            "key.keyboard.up" => { self.scroll(1.0); ScreenAction::None },
            _ => ScreenAction::None,
        }
    }
    pub fn ch(&mut self, _: char) {}
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let left = ((size[0] - 360.0) / 2.0).max(4.0);
        let width = (size[0] - left - 4.0).clamp(0.0, 358.0);
        let scroll = self.scroll.min(self.content_height.get().saturating_sub(self.viewport.get()));
        if mouse[1] >= 26.0 && mouse[1] < size[1] - 20.0 && in_rect(mouse, [left, 30.0 - scroll as f32, width, 20.0]) { ScreenAction::Back } else { ScreenAction::None }
    }
    pub fn scroll(&mut self, delta: f64) {
        let max = self.content_height.get().saturating_sub(self.viewport.get());
        if delta < 0.0 { self.scroll = self.scroll.saturating_add((-delta * 24.0) as usize).min(max); }
        if delta > 0.0 { self.scroll = self.scroll.saturating_sub((delta * 24.0) as usize); }
    }
    pub fn tick(&mut self) {}
    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let left = ((size[0] - 360.0) / 2.0).max(4.0);
        let width = (size[0] - left - 4.0).clamp(0.0, 360.0);
        d.text(&crate::toast::fit(d, "Notification history", width), [left, 10.0], TEXT, false);
        let mut lines = Vec::new();
        if self.history.is_empty() { lines.push("No notifications this session".to_string()); }
        for toast in &self.history {
            lines.extend(wrap(d, &format!("{} {}", toast.title, notification_age(toast.born_ms, now)), width));
            lines.extend(wrap(d, &toast.body, width.min(350.0)));
        }
        let content = 54 + lines.len() * 14;
        self.content_height.set(content);
        self.viewport.set((size[1] - 24.0).max(0.0) as usize);
        let scroll = self.scroll.min(content.saturating_sub(self.viewport.get()));
        if width <= 0.0 || size[1] <= 46.0 { return; }
        if d.push_clip([left, 26.0, width, size[1] - 46.0]).is_ok() {
            button(d, [left, 30.0 - scroll as f32, width.min(358.0), 20.0], "Back", mouse, false, true);
            for (i, line) in lines.iter().enumerate() { d.text(&crate::toast::fit(d, line, width), [left, 54.0 + i as f32 * 14.0 - scroll as f32], TEXT, false); }
            let _ = d.pop_clip();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;
    #[test]
    fn live_age_updates_without_refresh_and_handles_clock_regression() {
        let s = NotificationsScreen::new(vec![Toast { title: "Title".into(), body: "".into(), born_ms: 1000 }]);
        for (now, age) in [(999, "0 seconds"), (1999, "0 seconds"), (2000, "1 second"), (3000, "2 seconds")] {
            let mut d = MockDraw::default();
            s.draw(&mut d, [800.0, 600.0], [0.0; 2], now);
            assert!(d.texts.iter().any(|t| t.0 == format!("Title [{age} ago]")));
            assert_eq!(d.clip_depth, 0);
        }
    }

    #[test]
    fn small_windows_wrap_and_keep_back_hitbox_inside_viewport() {
        let mut s = NotificationsScreen::new(vec![Toast { title: "Title".into(), body: "界".repeat(50), born_ms: 0 }]);
        let mut d = MockDraw::default();
        s.draw(&mut d, [80.0, 100.0], [0.0; 2], 1000);
        assert!(d.texts.iter().all(|t| t.0.chars().count() <= 12));
        assert_eq!(d.clips[0], [4.0, 26.0, 72.0, 54.0]);
        assert_eq!(s.click([40.0, 35.0], [80.0, 100.0]), ScreenAction::Back);
        assert_eq!(s.click([79.0, 35.0], [80.0, 100.0]), ScreenAction::None);
        s.scroll(-1000.0);
        s.refresh(vec![]);
        let mut d = MockDraw::default();
        s.draw(&mut d, [80.0, 100.0], [0.0; 2], 1000);
        assert_eq!(s.click([40.0, 35.0], [80.0, 100.0]), ScreenAction::Back);
        for size in [[8.0, 8.0], [0.0, 0.0]] {
            let mut d = MockDraw::default();
            s.draw(&mut d, size, [0.0; 2], 1000);
            assert!(d.clips.is_empty());
            assert_eq!(d.clip_depth, 0);
        }
    }

    #[test]
    fn empty_and_age_and_wrapping() {
        let mut d = MockDraw::default();
        let mut s = NotificationsScreen::new(vec![]);
        s.draw(&mut d, [800.0, 600.0], [0.0, 0.0], 0);
        assert!(d.texts.iter().any(|t| t.0 == "No notifications this session"));
        s.refresh(vec![Toast { title: "Title".into(), body: "x".repeat(70), born_ms: 1000 }]);
        let mut d = MockDraw::default();
        s.draw(&mut d, [800.0, 600.0], [0.0, 0.0], 2000);
        assert!(d.texts.iter().any(|t| t.0 == "Title [1 second ago]"));
        assert!(d.texts.iter().filter(|t| t.0.starts_with('x')).count() >= 2);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
    }
}
