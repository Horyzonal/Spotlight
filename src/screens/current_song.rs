//! Current song screen. The coordinator drains `pending` after each input,
//! applies it to the player, and calls `sync` with the resulting snapshot.

use super::music_ui::{MusicOp, NowPlaying};
use super::{button, color, draw_panel, fit, in_rect, screen_bg, shadow, ScreenAction};
use crate::themes::ThemeColor as C;

pub struct CurrentSongScreen {
    now: Option<NowPlaying>,
    selected: usize,
    pub pending: Option<MusicOp>,
}

impl CurrentSongScreen {
    pub fn new(now: Option<NowPlaying>) -> Self {
        Self { now, selected: 0, pending: None }
    }

    pub fn sync(&mut self, now: Option<NowPlaying>) { self.now = now; }

    fn panel(size: [f32; 2]) -> [f32; 4] {
        let w = 380.0_f32.min((size[0] - 16.0).max(1.0));
        let h = 408.0_f32.min((size[1] - 12.0).max(1.0));
        [(size[0] - w) / 2.0, (size[1] - h) / 2.0, w, h]
    }

    fn controls(p: [f32; 4], index: usize) -> [f32; 4] {
        let [x, y, w, h] = p;
        let pad = 16.0_f32.min(w / 8.0);
        let center = 52.0_f32.min((w - 2.0 * pad).max(0.0));
        let side = ((w - 104.0) / 2.0).max(0.0);
        let top = y + h - 72.0;
        match index {
            0 => [x + (w - center) / 2.0, top, center, 30.0],
            1 => [x + pad, top + 5.0, side, 20.0],
            2 => [x + w - pad - side, top + 5.0, side, 20.0],
            _ => [x + (w - (w - 32.0).max(0.0).min(144.0)) / 2.0, top + 38.0, (w - 32.0).max(0.0).min(144.0), 20.0],
        }
    }

    fn activate(&mut self, index: usize) -> ScreenAction {
        match index {
            0 if self.now.is_some() => self.pending = Some(MusicOp::TogglePause),
            1 if self.now.is_some() => self.pending = Some(MusicOp::Stop),
            2 => return ScreenAction::Back,
            3 => return ScreenAction::Open("music"),
            _ => {}
        }
        ScreenAction::None
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.space" if modifiers & (2 | 4 | 8) == 0 => self.activate(0),
            "key.keyboard.tab" => {
                self.selected = (self.selected + if modifiers & 1 != 0 { 3 } else { 1 }) % 4;
                ScreenAction::None
            }
            "key.keyboard.left" | "key.keyboard.up" => {
                self.selected = self.selected.saturating_sub(1);
                ScreenAction::None
            }
            "key.keyboard.right" | "key.keyboard.down" => {
                self.selected = (self.selected + 1).min(3);
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" => self.activate(self.selected),
            _ => ScreenAction::None,
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = Self::panel(size);
        for i in 0..4 {
            if in_rect(mouse, Self::controls(panel, i)) {
                self.selected = i;
                return self.activate(i);
            }
        }
        ScreenAction::None
    }

    pub fn ch(&mut self, _c: char) {}
    pub fn scroll(&mut self, _delta: f64) {}
    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let p = Self::panel(size);
        draw_panel(d, p);
        if d.push_clip(p).is_err() { return; }
        let [x, y, w, h] = p;
        let centered = |d: &mut dyn mod_api::DrawContext, text: &str, y: f32, c: C| {
            let text = fit(d, text, (w - 16.0).max(0.0));
            d.text(&text, [x + (w - d.text_width(&text)) / 2.0, y], color(c), shadow());
        };
        centered(d, "NOW PLAYING", y + 12.0, C::TextMuted);
        let disc = 192.0_f32.min((w - 40.0).max(0.0)).min((h - 174.0).max(0.0));
        let dx = x + (w - disc) / 2.0;
        let dy = y + 34.0;
        if let Some(song) = &self.now {
            // Kotlin's String.hashCode and songArtwork palette, rendered as rectangles.
            let seed = song.id.encode_utf16().fold(0u32, |h, c| h.wrapping_mul(31).wrapping_add(c as u32));
            let phase = (seed & 255) as f64 / 32.0;
            let sun_x = 9 + ((seed >> 8) & 15) as i32;
            let sun_y = 7 + ((seed >> 16) & 7) as i32;
            let pixel = disc / 64.0;
            for py in 0..64 {
                for px in 0..64 {
                    let (a, b) = (px as f64 - 31.5, py as f64 - 31.5);
                    if a * a + b * b > 31.0 * 31.0 { continue; }
                    let (sx, sy) = (px / 2, py / 2);
                    let ridge = 20 + (5.0 * (sx as f64 * 0.19 + phase).sin()) as i32;
                    let shade = if sy > ridge + 4 { C::ButtonBackground }
                        else if sy > ridge { C::Border }
                        else if (sx - sun_x).pow(2) + (sy - sun_y).pow(2) < 16 { C::Text }
                        else { C::Accent };
                    d.fill([dx + px as f32 * pixel, dy + py as f32 * pixel, pixel, pixel], color(shade));
                }
            }
        } else if disc > 0.0 {
            centered(d, "Nothing playing", dy + disc / 2.0 - 4.0, C::TextMuted);
        }
        let text_y = dy + disc + 10.0;
        if text_y + 9.0 < Self::controls(p, 0)[1] {
            centered(d, self.now.as_ref().map_or("Choose something to play", |n| n.title.as_str()), text_y, C::Text);
            if text_y + 29.0 < Self::controls(p, 0)[1] {
                centered(d, self.now.as_ref().map_or("Open your music library below", |n| n.artist.as_deref().filter(|s| !s.is_empty()).unwrap_or("Unknown artist")), text_y + 20.0, C::TextMuted);
            }
            if text_y + 46.0 < Self::controls(p, 0)[1] {
                centered(d, match &self.now { Some(n) if n.paused => "Paused", Some(_) => "Playing", None => "No current song" }, text_y + 37.0, C::TextMuted);
            }
        }
        let labels = [if self.now.as_ref().is_some_and(|n| n.paused) { "Resume" } else { "Pause" }, "Stop", "Back", "Open library"];
        for (i, label) in labels.iter().enumerate() {
            let r = Self::controls(p, i);
            button(d, r, if i == 0 { "" } else { label }, mouse, self.selected == i, i >= 2 || self.now.is_some());
            if i == 0 {
                let ink = color(if self.now.is_some() { C::Text } else { C::ButtonTextDisabled });
                let cx = r[0] + r[2] / 2.0;
                let cy = r[1] + r[3] / 2.0;
                if self.now.as_ref().is_some_and(|song| !song.paused) {
                    d.fill([cx - 5.0, cy - 6.0, 3.0, 12.0], ink);
                    d.fill([cx + 2.0, cy - 6.0, 3.0, 12.0], ink);
                } else {
                    for row in -6i32..=6 { d.fill([cx - 4.0, cy + row as f32, (9 - row.abs()) as f32, 1.0], ink); }
                }
            }
        }
        let _ = d.pop_clip();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    #[test]
    fn controls_and_snapshot() {
        let mut s = CurrentSongScreen::new(None);
        s.key("key.keyboard.space", 0);
        assert_eq!(s.pending, None);
        s.sync(Some(NowPlaying { id: "test".into(), label: "Track".into(), title: "Track".into(), artist: None, paused: false }));
        s.key("key.keyboard.space", 2);
        assert_eq!(s.pending, None);
        s.key("key.keyboard.space", 0);
        assert_eq!(s.pending.take(), Some(MusicOp::TogglePause));
        let p = CurrentSongScreen::panel([800.0, 600.0]);
        let r = CurrentSongScreen::controls(p, 1);
        s.click([r[0] + 1.0, r[1] + 1.0], [800.0, 600.0]);
        assert_eq!(s.pending.take(), Some(MusicOp::Stop));
        let r = CurrentSongScreen::controls(p, 3);
        assert_eq!(s.click([r[0] + 1.0, r[1] + 1.0], [800.0, 600.0]), ScreenAction::Open("music"));
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        let mut d = MockDraw::default();
        s.draw(&mut d, [800.0, 600.0], [0.0, 0.0], 0);
        assert!(d.texts.iter().any(|(text, _, _)| text == "Track"));
    }
}
