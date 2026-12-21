//! Mini-games ported from `dev.spotlight.core.games`: pure logic + `DrawContext`
//! rendering in GUI pixels (ARGB). The coordinator routes keys/ticks; no host calls.

pub mod dino;
pub mod game2048;
pub mod snake;
pub mod tetris;

pub use dino::DinoGame;
pub use game2048::Game2048;
pub use snake::SnakeGame;
pub use tetris::TetrisGame;

/// Panel background shared with the palette.
pub(crate) const BG: u32 = 0xFF19202B;

// deterministic xorshift64* with modulo reduction (bias ~n/2^64, irrelevant for
// games). Upgrade to a Kotlin-compatible PRNG only if seed-for-seed replay matters.
pub(crate) struct Rng(u64);

impl Rng {
    pub(crate) fn new(seed: u64) -> Self {
        let s = seed ^ 0x9E37_79B9_7F4A_7C15;
        Rng(if s == 0 { 1 } else { s })
    }

    fn next_u64(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    /// Value in `0..n`; callers guarantee `n > 0`.
    pub(crate) fn below(&mut self, n: usize) -> usize {
        (self.next_u64() % n as u64) as usize
    }

    pub(crate) fn shuffle<T>(&mut self, items: &mut [T]) {
        for i in (1..items.len()).rev() {
            let j = self.below(i + 1);
            items.swap(i, j);
        }
    }
}

/// Actions for the host to route from mouse clicks. Back is handled by the host.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Button { Restart, Pause, Back }

/// Hit-test the same buttons drawn by the games, in GUI pixels.
pub fn hit_test(size: [f32; 2], mouse: [f32; 2], pause: bool) -> Option<Button> {
    buttons(size, pause).into_iter().find_map(|(action, r)| {
        (mouse[0] >= r[0] && mouse[0] < r[0] + r[2] && mouse[1] >= r[1] && mouse[1] < r[1] + r[3]).then_some(action)
    })
}

fn buttons(size: [f32; 2], pause: bool) -> Vec<(Button, [f32; 4])> {
    if size[0] < 48.0 || size[1] < 28.0 { return Vec::new(); }
    let actions: &[Button] = if pause { &[Button::Restart, Button::Pause, Button::Back] } else { &[Button::Restart, Button::Back] };
    let gap = if pause { 4.0 } else { 8.0 };
    let width = ((size[0] - 24.0) / actions.len() as f32).floor().max(1.0).min(140.0);
    let left = (size[0] - width * actions.len() as f32 - gap * (actions.len() - 1) as f32) / 2.0;
    actions.iter().enumerate().map(|(i, &action)| (action, [left + i as f32 * (width + gap), size[1] - 28.0, width, 20.0])).collect()
}

fn wrap(d: &dyn mod_api::DrawContext, text: &str, width: f32) -> Vec<String> {
    let mut lines = Vec::new();
    let mut line = String::new();
    for word in text.split_whitespace() {
        let next = if line.is_empty() { word.to_owned() } else { format!("{line} {word}") };
        if !line.is_empty() && d.text_width(&next) > width {
            lines.push(std::mem::take(&mut line));
        }
        if !line.is_empty() { line.push(' '); }
        line.push_str(word);
    }
    if !line.is_empty() { lines.push(line); }
    lines
}

/// Draw screen chrome and return the board rectangle in GUI pixels.
pub(crate) fn chrome(d: &mut dyn mod_api::DrawContext, size: [f32; 2], title: &str, status: &str, hints: &str, pause: bool) -> [f32; 4] {
    let size = [size[0].max(0.0), size[1].max(0.0)];
    use crate::themes::ThemeColor as C;
    d.fill([0.0, 0.0, size[0], size[1]], crate::screens::color(C::ScreenBackground));
    let width = (size[0] - 16.0).max(0.0);
    let header: Vec<String> = format!("{title}
{status}").split('\n').flat_map(|line| wrap(d, line, width)).collect();
    let hints = wrap(d, hints, width);
    let button_list = buttons(size, pause);
    let bottom = (size[1] - 40.0).max(0.0);
    // Clip text at narrow sizes instead of overlapping controls or the board.
    let hints_height = (hints.len() as f32 * 9.0).min(bottom.max(0.0));
    let hints_top = (bottom - hints_height + 4.0).max(0.0);
    let header_bottom = (8.0 + header.len() as f32 * 9.0).min(hints_top);
    if d.push_clip([0.0, 0.0, size[0], header_bottom]).is_ok() {
        for (i, line) in header.iter().enumerate() { d.text(line, [8.0, 8.0 + i as f32 * 9.0], crate::screens::color(C::Text), crate::screens::shadow()); }
        let _ = d.pop_clip();
    }
    if d.push_clip([0.0, hints_top, size[0], hints_height]).is_ok() {
        for (i, line) in hints.iter().enumerate() { d.text(line, [8.0, hints_top + i as f32 * 9.0], crate::screens::color(C::TextMuted), crate::screens::shadow()); }
        let _ = d.pop_clip();
    }
    for (action, rect) in button_list {
        crate::screens::button(d, rect, "", [-1.0, -1.0], false, true);
        let label = match action { Button::Restart => "Restart [R]", Button::Pause => "Pause / Resume [P]", Button::Back => "Back [Esc]" };
        if d.push_clip(rect).is_ok() {
            let w = d.text_width(label);
            d.text(label, [rect[0] + ((rect[2] - w) / 2.0).max(0.0), rect[1] + 6.0], crate::screens::color(C::Text), crate::screens::shadow());
            let _ = d.pop_clip();
        }
    }
    let top = (header_bottom + 8.0).min(hints_top);
    [8.0_f32.min(size[0] / 2.0), top, width, (bottom - hints_height - top).max(0.0)]
}

/// Centered grid layout: cell size from `min(size)/grid`, returns origin + cell.
pub(crate) fn grid(size: [f32; 2], cols: usize, rows: usize) -> ([f32; 2], f32) {
    let cell = (size[0] / cols as f32).min(size[1] / rows as f32);
    let w = cell * cols as f32;
    let h = cell * rows as f32;
    ([(size[0] - w) / 2.0, (size[1] - h) / 2.0], cell)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rng_deterministic_and_bounded() {
        let mut a = Rng::new(0);
        let mut b = Rng::new(0);
        for _ in 0..100 {
            let v = a.below(7);
            assert_eq!(v, b.below(7));
            assert!(v < 7);
        }
        assert_ne!(Rng::new(0).next_u64(), Rng::new(1).next_u64());
    }

    #[test]
    fn shuffle_permutes() {
        let mut v: Vec<usize> = (0..7).collect();
        Rng::new(42).shuffle(&mut v);
        v.sort_unstable();
        assert_eq!(v, (0..7).collect::<Vec<_>>());
    }

    #[test]
    fn button_geometry_and_hits() {
        for size in [[800.0, 600.0], [160.0, 100.0], [48.0, 28.0]] {
            for pause in [false, true] {
                let rects = buttons(size, pause);
                for (i, &(action, r)) in rects.iter().enumerate() {
                    assert!(r[0] >= 0.0 && r[1] >= 0.0 && r[0] + r[2] <= size[0] && r[1] + r[3] <= size[1]);
                    assert_eq!(hit_test(size, [r[0] + r[2] / 2.0, r[1] + r[3] / 2.0], pause), Some(action));
                    if i > 0 { assert!(rects[i - 1].1[0] + rects[i - 1].1[2] <= r[0]); }
                }
                assert_eq!(hit_test(size, [-1.0, -1.0], pause), None);
            }
        }
        assert!(buttons([47.0, 100.0], false).is_empty());
        assert!(buttons([100.0, 27.0], true).is_empty());
    }

    #[test]
    fn grid_centers() {
        let (origin, cell) = grid([800.0, 600.0], 20, 16);
        assert_eq!(cell, 37.5);
        assert_eq!(origin, [25.0, 0.0]);
        let (origin, cell) = grid([100.0, 100.0], 4, 4);
        assert_eq!(cell, 25.0);
        assert_eq!(origin, [0.0, 0.0]);
    }
}
