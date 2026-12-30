//! Top-right toast stack, drawn on the `spotlight:toasts` GUI layer.

use std::collections::VecDeque;

pub const TOAST_MS: u64 = 4000;
const W: f32 = 200.0;
const H: f32 = 36.0;
const LINE_H: f32 = 9.0;
const GAP: f32 = 4.0;
const MARGIN: f32 = 8.0;
const MAX_VISIBLE: usize = 4;
const PANEL: u32 = 0xF0101722;
const BORDER: u32 = 0xFF415877;
const ACCENT: u32 = 0xFF81B8FF;
const TITLE: u32 = 0xFFF2F5FC;
const BODY: u32 = 0xFF9DADC3;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Toast {
    pub title: String,
    pub body: String,
    pub born_ms: u64,
}

/// Visible queue oldest first; session history newest first.
pub struct Toasts {
    queue: VecDeque<Toast>,
    history: VecDeque<Toast>,
    animations: bool,
    animation_speed: f32,
}

impl Toasts {
    pub fn new() -> Self {
        Self { queue: VecDeque::new(), history: VecDeque::new(), animations: true, animation_speed: 1.0 }
    }

    /// Settings percentage, matching Kotlin's 50–200% range. Does not change expiry.
    pub fn set_animation_settings(&mut self, enabled: bool, speed_percent: u32) {
        self.animations = enabled;
        self.animation_speed = speed_percent.clamp(50, 200) as f32 / 100.0;
    }

    pub fn push(&mut self, title: &str, body: &str, now_ms: u64) {
        self.expire(now_ms);
        let toast = Toast { title: title.to_owned(), body: body.to_owned(), born_ms: now_ms };
        self.queue.push_back(toast.clone());
        self.history.push_back(toast);
        if self.history.len() > 200 { self.history.pop_front(); }
        while self.queue.len() > MAX_VISIBLE { self.queue.pop_front(); }
    }

    pub fn history(&self) -> impl DoubleEndedIterator<Item = &Toast> {
        self.history.iter().rev()
    }

    pub fn len(&self) -> usize { self.queue.len() }

    pub fn expire(&mut self, now_ms: u64) {
        self.queue.retain(|t| now_ms.saturating_sub(t.born_ms) < TOAST_MS);
    }

    pub fn draw(&mut self, draw: &mut dyn mod_api::DrawContext, now_ms: u64) {
        self.expire(now_ms);
        let [screen_w, screen_h] = draw.size();
        let width = W.min((screen_w - 2.0 * MARGIN).max(0.0));
        if width <= 10.0 || screen_h <= MARGIN { return; }
        if draw.push_clip([0.0, 0.0, screen_w.max(0.0), screen_h.max(0.0)]).is_err() { return; }
        let x0 = screen_w - MARGIN - width;
        let mut y = MARGIN;
        for t in &self.queue {
            let lines = wrap(draw, &t.body, width - 10.0);
            let height = H.max(22.0 + lines.len() as f32 * LINE_H);
            if y >= screen_h { break; }
            let age = now_ms.saturating_sub(t.born_ms);
            let (alpha, slide) = motion(age, self.animations, self.animation_speed);
            let top = y;
            y += height + GAP;
            if alpha <= 0.0 { continue; }
            let x = x0 + slide;
            let fade = |color: u32| (color & 0x00FFFFFF) | ((((color >> 24) as f32 * alpha) as u32) << 24);
            draw.fill([x, top, width, height], fade(PANEL));
            draw.fill([x, top, width, 1.0], fade(BORDER));
            draw.fill([x, top + height - 1.0, width, 1.0], fade(BORDER));
            draw.fill([x + width - 1.0, top, 1.0, height], fade(BORDER));
            draw.fill([x, top, 2.0, height], fade(ACCENT));
            let bar = ((width - 4.0) * (1.0 - age as f32 / TOAST_MS as f32)).floor();
            draw.fill([x + 2.0, top + height - 2.0, bar, 2.0], fade(ACCENT));
            if draw.push_clip([x + 6.0, top, width - 10.0, height]).is_ok() {
                let age = notification_age(t.born_ms, now_ms);
                let age_w = draw.text_width(&age);
                let title = fit(draw, &t.title, (width - age_w - 16.0).max(0.0));
                draw.text(&title, [x + 6.0, top + 4.0], fade(TITLE), false);
                draw.text(&age, [x + width - 5.0 - age_w, top + 4.0], fade(BODY), false);
                for (i, line) in lines.iter().enumerate() {
                    draw.text(line, [x + 6.0, top + 18.0 + i as f32 * LINE_H], fade(BODY), false);
                }
                let _ = draw.pop_clip();
            }
        }
        let _ = draw.pop_clip();
    }
}

fn motion(age: u64, enabled: bool, speed: f32) -> (f32, f32) {
    if !enabled { return (1.0, 0.0); }
    let entrance = (age as f32 * speed / 250.0).clamp(0.0, 1.0);
    let exit = (1.0 - TOAST_MS.saturating_sub(age) as f32 * speed / 300.0).clamp(0.0, 1.0).powi(3);
    let back = entrance - 1.0;
    let eased = (1.0 + 2.70158 * back.powi(3) + 1.70158 * back.powi(2)).clamp(0.0, 1.0);
    ((1.0 - (1.0 - entrance).powi(3)) * (1.0 - exit), 20.0 * (1.0 - eased) + 20.0 * exit)
}

pub(crate) fn notification_age(born_ms: u64, now_ms: u64) -> String {
    let seconds = now_ms.saturating_sub(born_ms) / 1000;
    format!("[{seconds} {} ago]", if seconds == 1 { "second" } else { "seconds" })
}

/// Word wrap, retaining explicit blank lines and splitting oversized Unicode words.
pub(crate) fn wrap(draw: &dyn mod_api::DrawContext, text: &str, max_w: f32) -> Vec<String> {
    let mut lines = Vec::new();
    for paragraph in text.split('\n') {
        let mut part = String::new();
        for word in paragraph.split_whitespace() {
            let candidate = if part.is_empty() { word.to_owned() } else { format!("{part} {word}") };
            if draw.text_width(&candidate) > max_w && !part.is_empty() {
                lines.push(std::mem::take(&mut part));
            }
            if !part.is_empty() { part.push(' '); }
            for c in word.chars() {
                let previous_len = part.len();
                part.push(c);
                if draw.text_width(&part) > max_w && previous_len > 0 {
                    part.pop();
                    lines.push(std::mem::take(&mut part));
                    part.push(c);
                }
            }
        }
        lines.push(part);
    }
    lines
}

pub(crate) fn fit(draw: &dyn mod_api::DrawContext, text: &str, max_w: f32) -> String {
    if draw.text_width(text) <= max_w { return text.to_owned(); }
    let mut out = String::new();
    for c in text.chars() {
        out.push(c);
        if draw.text_width(&out) > max_w { out.pop(); break; }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    #[test]
    fn history_is_bounded_newest_first_and_survives_expiry() {
        let mut t = Toasts::new();
        for i in 0..205 { t.push(&i.to_string(), "body", i); }
        t.expire(10000);
        let entries: Vec<_> = t.history().collect();
        assert_eq!(entries.len(), 200);
        assert_eq!(entries.first().unwrap().title, "204");
        assert_eq!(entries.last().unwrap().title, "5");
    }

    #[test]
    fn four_visible_and_exact_expiry_on_push_and_draw() {
        let mut t = Toasts::new();
        for i in 0..6 { t.push(&i.to_string(), "", 1000); }
        assert_eq!(t.queue.iter().map(|t| t.title.as_str()).collect::<Vec<_>>(), ["2", "3", "4", "5"]);
        t.expire(999);
        assert_eq!(t.len(), 4);
        t.expire(4999);
        assert_eq!(t.len(), 4);
        let mut d = MockDraw::default();
        t.draw(&mut d, 5000);
        assert_eq!(t.len(), 0);
        assert!(d.fills.is_empty());
        t.push("old", "", 0);
        t.push("new", "", TOAST_MS);
        assert_eq!(t.len(), 1);
        assert_eq!(t.history().count(), 8);
    }

    #[test]
    fn animation_boundaries_and_speed() {
        assert_eq!(motion(0, true, 1.0), (0.0, 20.0));
        assert_eq!(motion(250, true, 1.0), (1.0, 0.0));
        assert_eq!(motion(3700, true, 1.0), (1.0, 0.0));
        assert_eq!(motion(4000, true, 1.0), (0.0, 20.0));
        assert_eq!(motion(125, true, 2.0), (1.0, 0.0));
        assert_eq!(motion(500, true, 0.5), (1.0, 0.0));
        assert_eq!(motion(3400, true, 0.5), (1.0, 0.0));
        let (alpha, slide) = motion(3999, true, 1.0);
        assert!(alpha > 0.0 && alpha < 0.02 && slide > 19.0);
    }

    #[test]
    fn disabled_animations_still_drain_age_and_expire() {
        let mut t = Toasts::new();
        t.set_animation_settings(false, 100);
        t.push("a", "body", 1000);
        for now in [999, 1000, 2000, 4999] {
            let mut d = MockDraw::default();
            t.draw(&mut d, now);
            assert_eq!(d.fills[0], ([592.0, 8.0, W, H], PANEL));
            assert_eq!(d.fills[5].0[0], 594.0);
            let remaining = 1.0 - now.saturating_sub(1000) as f32 / TOAST_MS as f32;
            assert_eq!(d.fills[5].0[2], (196.0 * remaining).floor());
            assert!(d.texts.iter().any(|t| t.0 == notification_age(1000, now)));
            assert_eq!(d.clip_depth, 0);
        }
        let mut d = MockDraw::default();
        t.draw(&mut d, 5000);
        assert!(d.fills.is_empty());
        t.set_animation_settings(true, 0);
        assert_eq!(t.animation_speed, 0.5);
        t.set_animation_settings(true, 999);
        assert_eq!(t.animation_speed, 2.0);
    }

    #[test]
    fn wrapping_and_dynamic_stack_height() {
        let mut d = MockDraw::default();
        assert_eq!(wrap(&d, "one two\n\n你好世界", 24.0), ["one", "two", "", "你好世界"]);
        let mut t = Toasts::new();
        t.set_animation_settings(false, 100);
        t.push("long title" , &"界".repeat(70), 0);
        t.push("next", "", 0);
        t.draw(&mut d, 1000);
        assert_eq!(d.fills[0].0[3], 49.0);
        assert_eq!(d.fills[6].0[1], 61.0);
        assert_eq!(d.texts.iter().filter(|t| t.0.starts_with('界')).count(), 3);
    }

    #[test]
    fn small_windows_clip_and_shrink_without_negative_geometry() {
        struct SmallDraw { inner: MockDraw, size: [f32; 2] }
        impl mod_api::DrawContext for SmallDraw {
            fn size(&self) -> [f32; 2] { self.size }
            fn fill(&mut self, rect: [f32; 4], color: u32) { self.inner.fill(rect, color); }
            fn text(&mut self, text: &str, at: [f32; 2], color: u32, shadow: bool) { self.inner.text(text, at, color, shadow); }
            fn text_width(&self, text: &str) -> f32 { self.inner.text_width(text) }
            fn push_clip(&mut self, rect: [f32; 4]) -> Result<(), mod_api::GuiClipRefusal> { self.inner.push_clip(rect) }
            fn pop_clip(&mut self) -> Result<(), mod_api::GuiClipRefusal> { self.inner.pop_clip() }
        }
        let mut t = Toasts::new();
        t.set_animation_settings(false, 100);
        for _ in 0..4 { t.push("title", &"界".repeat(40), 0); }
        for size in [[80.0, 60.0], [8.0, 8.0], [0.0, 0.0]] {
            let mut d = SmallDraw { inner: MockDraw::default(), size };
            t.draw(&mut d, 0);
            assert_eq!(d.inner.clip_depth, 0);
            assert!(d.inner.fills.iter().all(|(r, _)| r.iter().all(|v| v.is_finite() && *v >= 0.0)));
            if size[0] == 80.0 {
                assert_eq!(d.inner.fills[0].0[2], 64.0);
                assert_eq!(d.inner.clips[0], [0.0, 0.0, 80.0, 60.0]);
            } else { assert!(d.inner.fills.is_empty()); }
        }
    }

    #[test]
    fn age_second_boundaries() {
        for (now, expected) in [(999, "[0 seconds ago]"), (1999, "[0 seconds ago]"), (2000, "[1 second ago]"), (3000, "[2 seconds ago]")] {
            assert_eq!(notification_age(1000, now), expected);
        }
    }
}
