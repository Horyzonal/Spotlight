//! Top-right toast stack, drawn on the `spotlight:toasts` GUI layer.

use std::collections::VecDeque;

/// Lifetime of one toast.
pub const TOAST_MS: u64 = 5000;

const W: f32 = 160.0;
const H: f32 = 28.0;
const GAP: f32 = 4.0;
const MARGIN: f32 = 8.0;
const MAX_VISIBLE: usize = 5;
const SLIDE_MS: f32 = 150.0;
const SLIDE_PX: f32 = 20.0;

const PANEL: u32 = 0xF0101014;
const ACCENT: u32 = 0xFF7C5CFF;
const TITLE: u32 = 0xFFFFFFFF;
const BODY: u32 = 0xFFA0A0A8;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Toast {
    pub title: String,
    pub body: String,
    pub born_ms: u64,
}

/// Queue of visible toasts, oldest first (drawn top to bottom).
pub struct Toasts {
    queue: VecDeque<Toast>,
    history: VecDeque<Toast>,
}

impl Toasts {
    pub fn new() -> Self {
        Self { queue: VecDeque::new(), history: VecDeque::new() }
    }

    /// Append a toast; cap at 5 visible, dropping the oldest.
    pub fn push(&mut self, title: &str, body: &str, now_ms: u64) {
        let toast = Toast {
            title: title.to_owned(),
            body: body.to_owned(),
            born_ms: now_ms,
        };
        self.queue.push_back(toast.clone());
        self.history.push_back(toast);
        if self.history.len() > 200 { self.history.pop_front(); }
        while self.queue.len() > MAX_VISIBLE {
            self.queue.pop_front();
        }
    }

    pub fn history(&self) -> impl DoubleEndedIterator<Item = &Toast> {
        self.history.iter().rev()
    }

    pub fn len(&self) -> usize {
        self.queue.len()
    }

    /// Drop toasts whose age reached `TOAST_MS`. Pure; no drawing.
    pub fn expire(&mut self, now_ms: u64) {
        self.queue.retain(|t| now_ms.saturating_sub(t.born_ms) < TOAST_MS);
    }

    /// Expire, then draw the stack top-right with slide-in and a draining progress bar.
    pub fn draw(&mut self, draw: &mut dyn mod_api::DrawContext, now_ms: u64) {
        self.expire(now_ms);
        let x0 = (draw.size()[0] - MARGIN - W).max(0.0);
        for (i, t) in self.queue.iter().enumerate() {
            let age = now_ms.saturating_sub(t.born_ms);
            let y = MARGIN + i as f32 * (H + GAP);
            let k = (age as f32 / SLIDE_MS).min(1.0);
            let x = x0 + (1.0 - k * k * (3.0 - 2.0 * k)) * SLIDE_PX;
            draw.fill([x, y, W, H], PANEL);
            draw.fill([x, y, 2.0, H], ACCENT);
            draw.text(&t.title, [x + 6.0, y + 4.0], TITLE, false);
            // names). Upgrade: reserve "…" width and clip the title too if long strings appear.
            let body = fit(draw, &t.body, W - 10.0);
            draw.text(&body, [x + 6.0, y + 15.0], BODY, false);
            // Remaining bar right-anchored so the drain sweeps left→right over TOAST_MS.
            let bar = (W - 4.0) * (1.0 - age as f32 / TOAST_MS as f32);
            draw.fill([x + 2.0 + (W - 4.0 - bar), y + H - 2.0, bar, 2.0], ACCENT);
        }
    }
}

/// Truncate `text` by chars until it fits `max_w` GUI pixels.
fn fit(draw: &dyn mod_api::DrawContext, text: &str, max_w: f32) -> String {
    if draw.text_width(text) <= max_w {
        return text.to_owned();
    }
    let mut out = String::new();
    for c in text.chars() {
        out.push(c);
        if draw.text_width(&out) > max_w {
            out.pop();
            break;
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct MockDraw {
        fills: Vec<([f32; 4], u32)>,
        texts: Vec<(String, [f32; 2], u32)>,
    }

    impl mod_api::DrawContext for MockDraw {
        fn size(&self) -> [f32; 2] {
            [400.0, 300.0]
        }
        fn fill(&mut self, rect: [f32; 4], argb: u32) {
            self.fills.push((rect, argb));
        }
        fn text(&mut self, text: &str, at: [f32; 2], argb: u32, _shadow: bool) {
            self.texts.push((text.to_owned(), at, argb));
        }
        fn text_width(&self, text: &str) -> f32 {
            text.chars().count() as f32 * 6.0
        }
    }

    fn titles(t: &Toasts) -> Vec<&str> {
        t.queue.iter().map(|x| x.title.as_str()).collect()
    }

    #[test]
    fn history_is_bounded_newest_first_and_survives_expiry() {
        let mut t = Toasts::new();
        for i in 0..205 { t.push(&i.to_string(), "body", i); }
        t.expire(10000);
        let entries: Vec<_> = t.history().collect();
        assert_eq!(entries.len(), 200);
        assert_eq!(entries.first().unwrap().title, "204");
        assert_eq!(entries.last().unwrap().title, "5");
        assert_eq!(entries[0].body, "body");
    }

    #[test]
    fn expire_drops_old() {
        let mut t = Toasts::new();
        t.push("a", "", 0);
        t.push("b", "", 4000);
        t.expire(4999);
        assert_eq!(t.len(), 2);
        t.expire(5000); // age exactly TOAST_MS drops
        assert_eq!(titles(&t), vec!["b"]);
    }

    #[test]
    fn expire_tolerates_clock_regression() {
        let mut t = Toasts::new();
        t.push("a", "", 1000);
        t.expire(0);
        assert_eq!(t.len(), 1);
    }

    #[test]
    fn cap_five_drops_oldest() {
        let mut t = Toasts::new();
        for i in 0..6 {
            t.push(&format!("t{i}"), "", 0);
        }
        assert_eq!(t.len(), 5);
        assert_eq!(titles(&t), vec!["t1", "t2", "t3", "t4", "t5"]);
    }

    #[test]
    fn push_ordering_oldest_first() {
        let mut t = Toasts::new();
        t.push("a", "", 0);
        t.push("b", "", 1);
        t.push("c", "", 2);
        assert_eq!(titles(&t), vec!["a", "b", "c"]);
    }

    #[test]
    fn draw_slides_in_then_settles() {
        let mut t = Toasts::new();
        t.push("a", "", 0);
        let mut d = MockDraw::default();
        t.draw(&mut d, 0);
        assert_eq!(d.fills[0], ([252.0, 8.0, W, H], PANEL)); // x0 232 + 20 slide
        let mut d = MockDraw::default();
        t.draw(&mut d, 150);
        assert_eq!(d.fills[0], ([232.0, 8.0, W, H], PANEL));
    }

    #[test]
    fn draw_expires_inside() {
        let mut t = Toasts::new();
        t.push("a", "", 0);
        let mut d = MockDraw::default();
        t.draw(&mut d, TOAST_MS);
        assert_eq!(t.len(), 0);
        assert!(d.fills.is_empty());
    }

    #[test]
    fn draw_stacks_and_clips_body() {
        let mut t = Toasts::new();
        t.push("a", &"x".repeat(30), 0); // 180px > 150px available
        t.push("b", "", 0);
        let mut d = MockDraw::default();
        t.draw(&mut d, 0);
        assert_eq!(d.fills[3].0[1], 40.0); // second panel y = 8 + 28 + 4
        assert_eq!(d.texts[1].0.chars().count(), 25); // 25 * 6 = 150
        assert_eq!(d.texts[1].2, BODY);
    }

    #[test]
    fn progress_bar_drains_left_to_right() {
        let mut t = Toasts::new();
        t.push("a", "", 0);
        let mut d = MockDraw::default();
        t.draw(&mut d, 0);
        assert_eq!(d.fills[2], ([254.0, 34.0, 156.0, 2.0], ACCENT)); // full, +20 slide-in
        let mut d = MockDraw::default();
        t.draw(&mut d, 2500);
        assert_eq!(d.fills[2], ([312.0, 34.0, 78.0, 2.0], ACCENT)); // half, right-anchored
    }
}
