//! Music player screen — port of ui/MusicPlayerScreen.kt over the runtime
//! music.rs catalog. Snapshot-driven: the coordinator owns `music::MusicPlayer`,
//! feeds now-playing/endless via `new`/`sync` (Kotlin refreshed every 5 ticks),
//! and drains `pending` inside the input hook that produced it
//! (`select`+`play`, `toggle_pause`, `stop`, `set_endless`+`save_prefs`), then
//! syncs the result back.
//!
//! Deviations (documented per plan):
//! - Skip is computed here over the *filtered* ids (Kotlin parity) via
//!   music::adjacent_music_track and queued as Play(next), not MusicPlayer::skip
//!   (which walks the full catalog).
//!   Endless flips optimistically and `sync` corrects it if the prefs save fails.

use crate::fuzzy;
use crate::music::{adjacent_music_track, MusicTrack};

use super::{screen_bg, List, Row, ScreenAction};

/// Coordinator snapshot of MusicPlayer::now_playing() + paused().
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NowPlaying {
    pub id: String,
    pub label: String,
    pub title: String,
    pub artist: Option<String>,
    pub paused: bool,
}

/// Host-write intent the fixed ScreenAction enum cannot carry.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MusicOp {
    /// select(id) + play(host)
    Play(String),
    TogglePause,
    Stop,
    /// set_endless(v) + save_prefs
    Endless(bool),
}

pub struct MusicScreen {
    tracks: Vec<MusicTrack>,
    query: String,
    cursor: usize,
    anchor: usize,
    search_positions: std::cell::RefCell<Vec<(usize, f32)>>,
    /// Indices into `tracks`, fuzzy-ranked.
    filtered: Vec<usize>,
    selected_id: Option<String>,
    now: Option<NowPlaying>,
    endless: bool,
    status: String,
    list: List,
    visible_tracks: std::cell::Cell<usize>,
    /// Coordinator: apply to MusicPlayer, then `sync`. One op per input event.
    pub pending: Option<MusicOp>,
}

impl MusicScreen {
    pub fn new(tracks: Vec<MusicTrack>, now: Option<NowPlaying>, endless: bool) -> Self {
        let mut s = MusicScreen {
            tracks,
            query: String::new(),
            cursor: 0,
            anchor: 0,
            search_positions: std::cell::RefCell::new(Vec::new()),
            filtered: Vec::new(),
            selected_id: None,
            now,
            endless,
            status: String::new(),
            list: List::new(Vec::new()),
            visible_tracks: std::cell::Cell::new(1),
            pending: None,
        };
        s.rebuild();
        s
    }

    /// Kotlin refresh(): now-playing line + pause/endless labels.
    pub fn sync(&mut self, now: Option<NowPlaying>, endless: bool) {
        self.now = now;
        self.endless = endless;
        self.rebuild();
    }

    /// Refresh after resource/language changes; retain query and selection by ID.
    pub fn sync_catalog(&mut self, tracks: Vec<MusicTrack>) {
        self.tracks = tracks;
        self.rebuild();
    }

    pub fn set_status(&mut self, status: String) {
        self.status = status;
        self.rebuild();
    }

    fn rebuild(&mut self) {
        self.search_positions.borrow_mut().clear();
        let cands: Vec<String> = self.tracks.iter().map(|t| format!("{} · {}", t.label(), t.id)).collect();
        let refs: Vec<&str> = cands.iter().map(|s| s.as_str()).collect();
        self.filtered = fuzzy::rank(&self.query, &refs).into_iter().map(|(i, _)| i).collect();
        let now_line = match &self.now {
            Some(n) => format!("Now playing: {} · {}", n.label, if n.paused { "Paused" } else { "Playing" }),
            None => "No music playing".to_string(),
        };
        let mut rows = vec![
            Row::Label(now_line),
            Row::Label(format!("Search: {}_", self.query)),
            Row::Buttons(vec![
                "Previous".into(),
                "Next".into(),
                if self.now.as_ref().map(|n| n.paused).unwrap_or(false) { "Resume".into() } else { "Pause".into() },
                format!("Endless: {}", if self.endless { "On" } else { "Off" }),
            ]),
        ];
        for &i in &self.filtered {
            rows.push(Row::Buttons(vec![self.tracks[i].label()]));
        }
        rows.push(Row::Buttons(vec!["Play / loop".into(), "Stop".into(), "Back".into()]));
        rows.push(Row::Label(if self.status.is_empty() {
            format!("{} loaded music matches · Client-only · Selected track loops", self.filtered.len())
        } else {
            self.status.clone()
        }));
        self.list.set_rows(rows);
        // Kotlin selects the first match when the previous selection disappears.
        if !self.selected_id.as_ref().is_some_and(|id| self.filtered.iter().any(|&i| &self.tracks[i].id == id)) {
            self.selected_id = self.filtered.first().map(|&i| self.tracks[i].id.clone());
        }
        if let Some(id) = &self.selected_id {
            if let Some(pos) = self.filtered.iter().position(|&i| &self.tracks[i].id == id) {
                self.list.sel = TRACK_BASE + pos;
            }
        }
    }

    /// Actions: 0 Previous, 1 Next, 2 Pause/Resume, 3 Endless,
    /// TRACK_BASE+i = track i, then Play/Stop/Back.
    fn activate(&mut self, action: usize, play: bool) -> ScreenAction {
        let n = self.filtered.len();
        match action {
            0 => self.skip(-1),
            1 => self.skip(1),
            2 => {
                if self.now.is_some() {
                    self.pending = Some(MusicOp::TogglePause);
                } else {
                    self.status = "No music playing".into();
                    self.rebuild();
                }
                ScreenAction::None
            }
            3 => {
                self.endless = !self.endless;
                self.pending = Some(MusicOp::Endless(self.endless));
                self.status = format!("Endless {}", if self.endless { "enabled" } else { "disabled" });
                self.rebuild();
                ScreenAction::None
            }
            a if a >= TRACK_BASE && a < TRACK_BASE + n => {
                let id = self.tracks[self.filtered[a - TRACK_BASE]].id.clone();
                self.selected_id = Some(id.clone());
                if play {
                    self.play_track(id);
                }
                ScreenAction::None
            }
            a if a == TRACK_BASE + n => {
                match self.selected_id.clone() {
                    Some(id) => self.play_track(id),
                    None => {
                        self.status = "Select a track first".into();
                        self.rebuild();
                        ScreenAction::None
                    }
                }
            }
            a if a == TRACK_BASE + n + 1 => {
                self.pending = Some(MusicOp::Stop);
                self.status = "Stop requested".into();
                self.rebuild();
                ScreenAction::None
            }
            a if a == TRACK_BASE + n + 2 => ScreenAction::Back,
            _ => ScreenAction::None,
        }
    }

    fn play_track(&mut self, id: String) -> ScreenAction {
        let label = self.tracks.iter().find(|t| t.id == id).map(|t| t.label()).unwrap_or_default();
        self.selected_id = Some(id.clone());
        self.pending = Some(MusicOp::Play(id));
        self.status = format!("Play requested: {label}");
        self.rebuild();
        ScreenAction::None
    }

    /// Kotlin skip: adjacent over the filtered ids from playing ?: selected.
    fn skip(&mut self, direction: i32) -> ScreenAction {
        let ids: Vec<String> = self.filtered.iter().map(|&i| self.tracks[i].id.clone()).collect();
        let cur = self.now.as_ref().map(|n| n.id.clone()).or_else(|| self.selected_id.clone());
        let Some(next) = adjacent_music_track(&ids, cur.as_deref(), direction) else {
            return ScreenAction::None;
        };
        self.play_track(next)
    }


    fn selection(&self) -> std::ops::Range<usize> {
        self.cursor.min(self.anchor)..self.cursor.max(self.anchor)
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let shift = modifiers & 1 != 0;
        let primary = modifiers & if cfg!(target_os = "macos") { 8 } else { 2 } != 0;
        let ctrl = modifiers & if cfg!(target_os = "macos") { 10 } else { 2 } != 0;
        let alt = modifiers & 4 != 0;
        if key == "key.keyboard.escape" {
            return ScreenAction::Back;
        }
        if ctrl && !alt {
            match key {
                "key.keyboard.left" => return self.skip(-1),
                "key.keyboard.right" => return self.skip(1),
                "key.keyboard.p" => return self.activate(2, false),
                "key.keyboard.e" => return self.activate(3, false),
                "key.keyboard.s" => return self.activate(TRACK_BASE + self.filtered.len() + 1, false),
                _ => {}
            }
        }
        if primary && !alt && key == "key.keyboard.a" {
            self.anchor = 0;
            self.cursor = self.query.len();
            return ScreenAction::None;
        }
        if modifiers & (2 | 4 | 8) == 0 && matches!(key, "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.home" | "key.keyboard.end") {
            let selection = self.selection();
            self.cursor = match key {
                "key.keyboard.home" => 0,
                "key.keyboard.end" => self.query.len(),
                "key.keyboard.left" if !shift && !selection.is_empty() => selection.start,
                "key.keyboard.right" if !shift && !selection.is_empty() => selection.end,
                "key.keyboard.left" => self.query[..self.cursor].char_indices().last().map_or(0, |(i, _)| i),
                _ => self.cursor + self.query[self.cursor..].chars().next().map_or(0, char::len_utf8),
            };
            if !shift { self.anchor = self.cursor; }
            return ScreenAction::None;
        }
        // Space types into the search (ch); not a button activation.
        if key == "key.keyboard.space" {
            return ScreenAction::None;
        }
        if modifiers & (2 | 4 | 8) == 0 && matches!(key, "key.keyboard.backspace" | "key.keyboard.delete") {
            let mut range = self.selection();
            if range.is_empty() {
                if key == "key.keyboard.backspace" {
                    range.start = self.query[..self.cursor].char_indices().last().map_or(0, |(i, _)| i);
                } else {
                    range.end += self.query[self.cursor..].chars().next().map_or(0, char::len_utf8);
                }
            }
            self.cursor = range.start;
            self.anchor = self.cursor;
            if !range.is_empty() { self.query.replace_range(range, ""); self.rebuild(); }
            return ScreenAction::None;
        }
        if modifiers & 6 == 0 && matches!(key, "key.keyboard.up" | "key.keyboard.down") {
            if !self.filtered.is_empty() {
                let pos = self.selected_id.as_ref().and_then(|id| self.filtered.iter().position(|&i| &self.tracks[i].id == id)).unwrap_or(0);
                let next = if key == "key.keyboard.up" { pos.saturating_sub(1) } else { (pos + 1).min(self.filtered.len() - 1) };
                self.selected_id = Some(self.tracks[self.filtered[next]].id.clone());
                self.list.sel = TRACK_BASE + next;
                self.list.scroll = self.list.scroll.min(next).max((next + 1).saturating_sub(self.visible_tracks.get().max(1)));
            }
            return ScreenAction::None;
        }
        if modifiers & 6 == 0 && matches!(key, "key.keyboard.enter" | "key.keyboard.keypad.enter") {
            if let Some(id) = self.selected_id.clone() { return self.play_track(id); }
            return ScreenAction::None;
        }
        match self.list.key(key) {
            Some(a) => self.activate(a, true),
            None => ScreenAction::None
        }
    }

    pub fn selected_text(&self) -> Option<String> {

        Some(self.query[self.selection()].to_owned())
    }

    pub fn cut_selection(&mut self) {

        let range = self.selection();
        if range.is_empty() { return; }
        self.cursor = range.start;
        self.anchor = self.cursor;
        self.query.replace_range(range, "");
        self.search_positions.borrow_mut().clear();
        self.rebuild();
    }

    pub fn paste(&mut self, text: &str) {

        let range = self.selection();
        let mut left = 256usize.saturating_sub(self.query.encode_utf16().count() - self.query[range.clone()].encode_utf16().count());
        let filtered: String = text.chars().filter(|c| !c.is_control()).take_while(|c| {
            if c.len_utf16() > left { return false; }
            left -= c.len_utf16();
            true
        }).collect();
        if filtered.is_empty() { return; }
        self.cursor = range.start + filtered.len();
        self.anchor = self.cursor;
        self.query.replace_range(range, &filtered);
        self.search_positions.borrow_mut().clear();
        self.rebuild();
    }

    pub fn ch(&mut self, c: char) {
        let selection = self.selection();
        let remaining = self.query.encode_utf16().count() - self.query[selection.clone()].encode_utf16().count();
        if !c.is_control() && remaining + c.len_utf16() <= 256 {
            self.cursor = selection.start;
            self.query.replace_range(selection, "");
            self.query.insert(self.cursor, c);
            self.cursor += c.len_utf8();
            self.anchor = self.cursor;
            self.rebuild();
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let [left, top, width, bottom] = geometry(size);
        if super::in_rect(mouse, [left, top + 14.0, width, 20.0]) {
            if let Some(&(index, _)) = self.search_positions.borrow().iter().min_by(|a, b| (a.1 - mouse[0]).abs().total_cmp(&(b.1 - mouse[0]).abs())) {
                self.cursor = index;
                self.anchor = index;
            }
            return ScreenAction::None;
        }
        let cap = ((bottom - top - 168.0).max(1.0) / 24.0).floor() as usize;
        let start = self.list.scroll.min(self.filtered.len().saturating_sub(cap.max(1)));
        for row in 0..cap.min(self.filtered.len().saturating_sub(start)) {
            if super::in_rect(mouse, [left, top + 38.0 + row as f32 * 24.0, width, 24.0]) { return self.activate(TRACK_BASE + start + row, false); }
        }
        for (y, n, base) in [(bottom - 126.0, 2, 0), (bottom - 102.0, 2, 2), (bottom - 22.0, 3, TRACK_BASE + self.filtered.len())] {
            for i in 0..n { if super::in_rect(mouse, super::button_row([left, y, width, 20.0], n, i)) { return self.activate(base + i, false); } }
        }
        ScreenAction::None
    }

    pub fn scroll(&mut self, delta: f64) {
        if delta < 0.0 { self.list.scroll = (self.list.scroll + 1).min(self.filtered.len().saturating_sub(1)); }
        else if delta > 0.0 { self.list.scroll = self.list.scroll.saturating_sub(1); }
    }

    /// Coordinator syncs every 5 ticks; nothing to animate here.
    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let [left, top, width, bottom] = geometry(size);
        let current = self.now.as_ref().map(|n| format!("Now playing: {} · {}", n.label, if n.paused { "Paused" } else { "Playing" })).unwrap_or_else(|| "No music playing".into());
        d.text(&super::fit(d, &current, width), [left, top + 2.0], super::color(crate::themes::ThemeColor::Text), super::shadow());
        search_editor(d, [left, top + 14.0, width, 20.0], &self.query, self.cursor, self.selection(), now_ms, Some(&self.search_positions));
        let cap = ((bottom - top - 168.0).max(1.0) / 24.0).floor() as usize;
        self.visible_tracks.set(cap.max(1));
        let start = self.list.scroll.min(self.filtered.len().saturating_sub(cap.max(1)));
        if d.push_clip([left, top + 38.0, width, (bottom - top - 168.0).max(1.0)]).is_ok() {
            for (row, &i) in self.filtered.iter().skip(start).take(cap).enumerate() {
                let selected = self.selected_id.as_deref() == Some(&self.tracks[i].id);
                super::button(d, [left + 8.0, top + 38.0 + row as f32 * 24.0, (width - 16.0).max(1.0), 20.0], &format!("{} · {}", self.tracks[i].label(), self.tracks[i].id), mouse, selected, true);
            }
            let _ = d.pop_clip();
        }
        let modifier = if cfg!(target_os = "macos") { "Cmd" } else { "Ctrl" };
        for (y, labels) in [(bottom-126.0, vec![format!("Previous ({modifier}+←)"), format!("Next ({modifier}+→)")]), (bottom-102.0, vec![format!("{} ({modifier}+P)", if self.now.as_ref().is_some_and(|n| n.paused) { "Resume" } else { "Pause" }), format!("Endless: {} ({modifier}+E)", if self.endless { "On" } else { "Off" })]), (bottom-22.0, vec!["Play / loop (Enter)".into(), format!("Stop current ({modifier}+S)"), "Back (Esc)".into()])] {
            for (i, label) in labels.iter().enumerate() { super::button(d, super::button_row([left, y, width, 20.0], labels.len(), i), label, mouse, false, y != bottom-102.0 || i != 0 || self.now.is_some()); }
        }
        for (y, text) in [(bottom-78.0, "Endless skips native music gaps; keeps biome and dimension choices"), (bottom-64.0, "Client-only · Selected track loops · ↑↓ Select"), (bottom-50.0, "Native background music suspended while player owns music")] { d.text(&super::fit(d, text, width), [left, y], super::color(crate::themes::ThemeColor::TextMuted), super::shadow()); }
        let status = if self.status.is_empty() { format!("{} loaded music matches", self.filtered.len()) } else { self.status.clone() };
        d.text(&super::fit(d, &status, width), [left, bottom-36.0], super::color(crate::themes::ThemeColor::Text), super::shadow());
    }
}

pub(super) fn search_input(d: &mut dyn mod_api::DrawContext, r: [f32; 4], text: &str, now: u64) {
    search_editor(d, r, text, text.len(), text.len()..text.len(), now, None);
}

fn search_editor(d: &mut dyn mod_api::DrawContext, r: [f32; 4], text: &str, cursor: usize, selection: std::ops::Range<usize>, now: u64, positions: Option<&std::cell::RefCell<Vec<(usize, f32)>>>) {
    use crate::themes::ThemeColor as C;
    let [x, y, w, h] = r;
    d.fill(r, super::color(C::ButtonBackground));
    let border = super::color(C::Accent);
    for edge in [[x, y, w, 1.0], [x, y + h - 1.0, w, 1.0], [x, y, 1.0, h], [x + w - 1.0, y, 1.0, h]] { d.fill(edge, border); }
    let available = (w - 9.0).max(0.0);
    let mut start = cursor;
    for (i, _) in text[..cursor].char_indices().rev() {
        if d.text_width(&text[i..cursor]) > available { break; }
        start = i;
    }
    let mut end = cursor;
    for (i, c) in text[cursor..].char_indices() {
        let next = cursor + i + c.len_utf8();
        if d.text_width(&text[start..next]) > available { break; }
        end = next;
    }
    let x_at = |d: &dyn mod_api::DrawContext, i: usize| x + 4.0 + d.text_width(&text[start..i]);
    if let Some(positions) = positions {
        let mut positions = positions.borrow_mut();
        positions.clear();
        for i in text[start..end].char_indices().map(|(i, _)| start + i).chain(std::iter::once(end)) {
            positions.push((i, x_at(d, i)));
        }
    }
    let a = selection.start.max(start).min(end);
    let b = selection.end.max(start).min(end);
    if a < b { d.fill([x_at(d, a), y + 4.0, x_at(d, b) - x_at(d, a), 12.0], super::color(C::Accent)); }
    let text_color = super::color(C::Text);
    d.text(&text[start..end], [x + 4.0, y + 6.0], text_color, super::shadow());
    if now / 500 % 2 == 0 { d.fill([x_at(d, cursor), y + 4.0, 1.0, 12.0], text_color); }
}

fn geometry(size: [f32; 2]) -> [f32; 4] {
    let width = (size[0] - 16.0).max(1.0).min(760.0);
    let top = ((size[1] - 430.0) / 2.0).max(4.0);
    [(size[0] - width) / 2.0, top, width, (size[1] - 4.0).min(top + 430.0)]
}

/// Flattened action index of the first track row (4 control buttons above).
const TRACK_BASE: usize = 4;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::music::catalog;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn screen() -> MusicScreen {
        MusicScreen::new(catalog(), None, false)
    }

    fn track_action(s: &MusicScreen, id: &str) -> usize {
        TRACK_BASE + s.filtered.iter().position(|&i| s.tracks[i].id == id).unwrap()
    }

    #[test]
    fn search_clipboard_replaces_selection_and_limits_utf16() {
        let mut s = screen();
        s.paste("a😀b\n");
        s.key("key.keyboard.left", 0);
        s.key("key.keyboard.left", 1);
        assert_eq!(s.selected_text().as_deref(), Some("😀"));
        s.cut_selection();
        assert_eq!(s.query, "ab");
        s.paste(&"😀".repeat(200));
        assert_eq!(s.query.encode_utf16().count(), 256);
    }

    #[test]
    fn catalog_refresh_removes_stale_selection_keeps_search() {
        let mut s = screen();
        s.query = "new_disc".into();
        let t = crate::music::translated_track("pack:records/new_disc", vec!["pack:music_disc.new".into()], |_| None);
        s.sync_catalog(vec![t.clone()]);
        assert_eq!(s.selected_id.as_deref(), Some(t.id.as_str()));
        assert_eq!(s.query, "new_disc");
        s.play_track(t.id.clone());
        assert_eq!(s.pending.take(), Some(MusicOp::Play(t.id)));
        s.sync_catalog(vec![]);
        assert_eq!(s.selected_id, None);
        s.skip(1);
        assert_eq!(s.pending, None);
    }

    #[test]
    fn enter_on_track_queues_play() {
        let mut s = screen();
        let id = s.tracks[s.filtered[0]].id.clone();
        s.list.sel = track_action(&s, &id);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert_eq!(s.pending, Some(MusicOp::Play(id)));
    }

    #[test]
    fn click_track_selects_only() {
        let mut s = screen();
        let panel = geometry(SIZE);
        let y = panel[1] + 43.0;
        assert_eq!(s.click([panel[0] + 20.0, y], SIZE), ScreenAction::None);
        assert!(s.pending.is_none());
        assert_eq!(s.selected_id, Some(s.tracks[s.filtered[0]].id.clone()));
    }

    #[test]
    fn search_filters_and_empty_query_keeps_all() {
        let mut s = screen();
        let all = s.filtered.len();
        assert!(all >= 40);
        for c in "sweden".chars() {
            s.ch(c);
        }
        assert!(s.filtered.len() < all);
        assert!(s.filtered.iter().any(|&i| s.tracks[i].id.contains("sweden")));
        for _ in 0..6 {
            s.key("key.keyboard.backspace", 0);
        }
        assert_eq!(s.filtered.len(), all);
    }

    #[test]
    fn unicode_search_editing_and_mouse() {
        let mut s = screen();
        for c in "a😀éz".chars() { s.ch(c); }
        s.key("key.keyboard.left", 0);
        s.key("key.keyboard.left", 1);
        s.ch('界');
        assert_eq!(s.query, "a😀界z");
        s.key("key.keyboard.backspace", 0);
        s.key("key.keyboard.delete", 0);
        assert_eq!(s.query, "a😀");
        s.key("key.keyboard.home", 0);
        s.key("key.keyboard.delete", 0);
        assert_eq!(s.query, "😀");
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-1.0, -1.0], 0);
        let position = s.search_positions.borrow().last().unwrap().1;
        let [_, top, _, _] = geometry(SIZE);
        s.click([position, top + 20.0], SIZE);
        assert_eq!(s.cursor, s.query.len());
        s.key("key.keyboard.backspace", 0);
        assert!(s.query.is_empty());
    }

    #[test]
    fn skip_wraps_within_filtered() {
        let mut s = screen();
        for c in "sweden".chars() {
            s.ch(c);
        }
        // Single match: skip in either direction replays it.
        let id = s.tracks[s.filtered[0]].id.clone();
        s.key("key.keyboard.right", 2); // ctrl
        assert_eq!(s.pending, Some(MusicOp::Play(id.clone())));
        s.key("key.keyboard.left", 2);
        assert_eq!(s.pending, Some(MusicOp::Play(id)));
    }

    #[test]
    fn skip_prefers_now_playing_over_selection() {
        let mut s = screen();
        let a = s.tracks[s.filtered[0]].id.clone();
        let b = s.tracks[s.filtered[1]].id.clone();
        s.selected_id = Some(a);
        s.sync(Some(NowPlaying { id: b.clone(), label: "B".into(), title: "B".into(), artist: None, paused: false }), false);
        s.key("key.keyboard.right", 2);
        let ids: Vec<String> = s.filtered.iter().map(|&i| s.tracks[i].id.clone()).collect();
        let expect = adjacent_music_track(&ids, Some(&b), 1).unwrap();
        assert_eq!(s.pending, Some(MusicOp::Play(expect)));
    }

    #[test]
    fn endless_and_pause_and_stop() {
        let mut s = screen();
        s.key("key.keyboard.e", 2);
        assert_eq!(s.pending, Some(MusicOp::Endless(true)));
        assert!(s.endless);
        // Pause without music: status only, no op.
        s.key("key.keyboard.p", 2);
        assert_eq!(s.pending, Some(MusicOp::Endless(true)));
        assert_eq!(s.status, "No music playing");
        s.sync(Some(NowPlaying { id: "x".into(), label: "X".into(), title: "X".into(), artist: None, paused: false }), true);
        s.key("key.keyboard.p", 2);
        assert_eq!(s.pending, Some(MusicOp::TogglePause));
        s.key("key.keyboard.s", 2);
        assert_eq!(s.pending, Some(MusicOp::Stop));
        // sync corrects an optimistic endless flip.
        s.sync(None, false);
        assert!(!s.endless);
    }

    #[test]
    fn back_and_escape() {
        let mut s = screen();
        let n = s.filtered.len();
        assert_eq!(s.activate(TRACK_BASE + n + 2, false), ScreenAction::Back);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
    }

    #[test]
    fn draw_uses_selected_theme_for_text() {
        use crate::themes::ThemeColor as C;
        let mut theme = crate::themes::Theme::default();
        theme.colors.insert(C::Text, 0xFF123456);
        theme.colors.insert(C::TextMuted, 0xFF654321);
        theme.colors.insert(C::ButtonBackground, 0xFF112233);
        theme.colors.insert(C::Accent, 0xFF445566);
        let mut d = MockDraw::default();
        crate::screens::with_theme(&theme, || screen().draw(&mut d, SIZE, [-1.0, -1.0], 0));
        let [left, top, width, _] = geometry(SIZE);
        assert!(d.fills.contains(&([left, top + 14.0, width, 20.0], 0xFF112233)));
        assert!(d.fills.contains(&([left, top + 14.0, width, 1.0], 0xFF445566)));
        assert!(d.texts.iter().any(|(text, _, color)| text == "No music playing" && *color == 0xFF123456));
        assert!(d.texts.iter().any(|(text, _, color)| text.starts_with("Endless skips") && *color == 0xFF654321));
        assert!(d.texts.iter().any(|(text, _, color)| text.contains("loaded music matches") && *color == 0xFF123456));
    }

    #[test]
    fn draw_smoke() {
        let mut s = screen();
        s.sync(Some(NowPlaying { id: "x".into(), label: "Sweden — C418".into(), title: "Sweden".into(), artist: Some("C418".into()), paused: true }), false);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        let texts: Vec<&str> = d.texts.iter().map(|(t, _, _)| t.as_str()).collect();
        assert!(texts.iter().any(|t| t.contains("loaded music matches")));
        assert!(texts.iter().any(|t| t.contains("Now playing: Sweden — C418 · Paused")));
        let modifier = if cfg!(target_os = "macos") { "Cmd" } else { "Ctrl" };
        assert!(texts.contains(&format!("Resume ({modifier}+P)").as_str()));
        assert!(texts.contains(&format!("Endless: Off ({modifier}+E)").as_str()));
        assert_eq!(d.clip_depth, 0);
    }
}
