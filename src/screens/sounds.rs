use crate::fuzzy;
use super::{button, in_rect, screen_bg, ScreenAction};
use crate::themes::ThemeColor as C;

pub enum SoundOp { Play(String), StopAll }
/// IDs are assigned by the caller and remain stable for the lifetime of each preview.
pub struct PlayingSound { pub id: u64, pub name: String }
pub enum SoundControl { Stop(u64), Volume(u64, f32), Pitch(u64, f32) }
pub struct SoundScreen {
    events: Vec<String>, filtered: Vec<usize>, query: String, playing_query: String, catalog_query: String,
    manual: bool, selected: usize, selected_sound: Option<String>, offset: usize, status: String, confirm: bool,
    cursor: usize, anchor: usize, search_positions: std::cell::RefCell<Vec<(usize, f32)>>,
    pub pending: Option<SoundOp>,
    pub pending_control: Option<SoundControl>,
    pub volume: f32, pub pitch: f32,
    playing: Vec<PlayingSound>,
    focus: usize, volume_text: String, pitch_text: String,
}
impl SoundScreen {
    pub fn new(mut events: Vec<String>) -> Self {
        events.sort();
        events.dedup();
        let mut s = Self { events, filtered: Vec::new(), query: String::new(), playing_query: String::new(), catalog_query: String::new(), manual: false, selected: 0, selected_sound: None, offset: 0, status: String::new(), confirm: false, cursor: 0, anchor: 0, search_positions: std::cell::RefCell::new(Vec::new()), pending: None, pending_control: None, volume: 1.0, pitch: 1.0, playing: Vec::new(), focus: 0, volume_text: "1".into(), pitch_text: "1".into() };
        s.rebuild(); s
    }
    /// Refresh registry events after resource reload; preserve current search/tab.
    pub fn sync_catalog(&mut self, mut events: Vec<String>) {
        events.sort();
        events.dedup();
        self.events = events;
        self.rebuild();
    }
    fn rebuild(&mut self) {
        self.search_positions.borrow_mut().clear();
        let refs: Vec<&str> = if self.manual { self.events.iter().map(String::as_str).collect() } else { self.playing.iter().map(|s| s.name.as_str()).collect() };
        self.filtered = fuzzy::rank(&self.query, &refs).into_iter().map(|(i, _)| i).collect();
        if self.manual { self.selected = self.filtered.iter().position(|&i| Some(&self.events[i]) == self.selected_sound.as_ref()).unwrap_or(0); }
        else { self.selected = self.selected.min(self.filtered.len().saturating_sub(1)); }
        if self.manual { self.selected_sound = self.filtered.get(self.selected).map(|&i| self.events[i].clone()); }
        self.offset = self.offset.min(self.selected);
    }
    /// Replace the caller-owned preview snapshot; excludes unrelated game sounds.
    pub fn sync_playing(&mut self, playing: Vec<PlayingSound>) {
        let selected = if self.manual { None } else { self.filtered.get(self.selected).map(|&i| self.playing[i].id) };
        self.playing = playing;
        self.rebuild();
        if let Some(id) = selected { if let Some(index) = self.filtered.iter().position(|&i| self.playing[i].id == id) { self.selected = index; } }
    }
    pub fn result(&mut self, message: String) { self.status = message; self.rebuild(); }
    fn tab(&mut self, manual: bool) {
        if self.manual == manual { return; }
        if self.manual { self.catalog_query = self.query.clone(); } else { self.playing_query = self.query.clone(); }
        self.manual = manual; self.query = if manual { self.catalog_query.clone() } else { self.playing_query.clone() };
        self.focus = 0; self.cursor = self.query.len(); self.anchor = self.cursor;
        self.selected = 0; self.offset = 0; self.status.clear(); self.rebuild();
    }
    fn remember_selection(&mut self) {
        if self.manual { self.selected_sound = self.filtered.get(self.selected).map(|&i| self.events[i].clone()); }
    }
    fn play(&mut self) {
        if self.manual {
            let values = (number(&self.volume_text, 0.0, 1.0), number(&self.pitch_text, 0.5, 2.0));
            let (Some(volume), Some(pitch)) = values else { self.status = "Volume must be 0–1; pitch must be 0.5–2 (finite numbers)".into(); return; };
            self.volume = volume; self.pitch = pitch;
        }
        if let Some(&i) = self.filtered.get(self.selected) { if self.manual { self.pending = Some(SoundOp::Play(self.events[i].clone())); } else { self.pending_control = Some(SoundControl::Stop(self.playing[i].id)); } }
    }
    fn text(&self) -> &String { match self.focus { 1 => &self.volume_text, 2 => &self.pitch_text, _ => &self.query } }
    fn text_mut(&mut self) -> &mut String { match self.focus { 1 => &mut self.volume_text, 2 => &mut self.pitch_text, _ => &mut self.query } }
    fn focus(&mut self, focus: usize) { self.focus = focus; self.cursor = self.text().len(); self.anchor = self.cursor; self.search_positions.borrow_mut().clear(); }
    fn changed(&mut self) { self.search_positions.borrow_mut().clear(); if self.focus == 0 { self.rebuild(); } }
    fn adjust(&mut self, volume: bool, delta: f32) {
        let value = if volume { &mut self.volume } else { &mut self.pitch };
        *value = (*value + delta).clamp(if volume { 0.0 } else { 0.5 }, if volume { 1.0 } else { 2.0 });
        if volume { self.volume_text = format!("{value:.1}"); } else { self.pitch_text = format!("{value:.1}"); }
        if !self.manual { if let Some(&i) = self.filtered.get(self.selected) { let id = self.playing[i].id; self.pending_control = Some(if volume { SoundControl::Volume(id, *value) } else { SoundControl::Pitch(id, *value) }); } }
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        if self.confirm {
            match key { "key.keyboard.escape" => self.confirm = false, "key.keyboard.enter" | "key.keyboard.keypad.enter" if modifiers & 2 != 0 && modifiers & 5 == 0 => { self.confirm = false; self.pending = Some(SoundOp::StopAll); }, _ => {} }
            return ScreenAction::None;
        }
        if key == "key.keyboard.tab" && modifiers & (2 | 4 | 8) == 0 {
            let count = if self.manual { 3 } else { 1 };
            self.focus((self.focus + if modifiers & 1 != 0 { count - 1 } else { 1 }) % count);
            return ScreenAction::None;
        }
        match key {
            "key.keyboard.escape" => return ScreenAction::Back,
            "key.keyboard.a" if modifiers & (if cfg!(target_os = "macos") { 8 } else { 2 }) != 0 && modifiers & 4 == 0 => { self.anchor = 0; self.cursor = self.text().len(); },
            "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.home" | "key.keyboard.end" if modifiers & (2 | 4 | 8) == 0 => {
                let range = self.selection();
                self.cursor = match key {
                    "key.keyboard.home" => 0,
                    "key.keyboard.end" => self.text().len(),
                    "key.keyboard.left" if modifiers & 1 == 0 && !range.is_empty() => range.start,
                    "key.keyboard.right" if modifiers & 1 == 0 && !range.is_empty() => range.end,
                    "key.keyboard.left" => self.text()[..self.cursor].char_indices().last().map_or(0, |(i, _)| i),
                    _ => self.cursor + self.text()[self.cursor..].chars().next().map_or(0, char::len_utf8),
                };
                if modifiers & 1 == 0 { self.anchor = self.cursor; }
            },
            "key.keyboard.backspace" | "key.keyboard.delete" if modifiers & (2 | 4 | 8) == 0 => {
                let mut range = self.selection();
                if range.is_empty() {
                    if key.ends_with("backspace") { range.start = self.text()[..self.cursor].char_indices().last().map_or(0, |(i, _)| i); }
                    else { range.end += self.text()[self.cursor..].chars().next().map_or(0, char::len_utf8); }
                }
                self.cursor = range.start; self.anchor = self.cursor;
                if !range.is_empty() { self.text_mut().replace_range(range, ""); self.changed(); }
            },
            "key.keyboard.up" if self.focus == 0 && modifiers & (2 | 4 | 8) == 0 => self.selected = self.selected.saturating_sub(1),
            "key.keyboard.down" if self.focus == 0 && modifiers & (2 | 4 | 8) == 0 => self.selected = (self.selected + 1).min(self.filtered.len().saturating_sub(1)),
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if self.focus == 0 && modifiers & (2 | 4 | 8) == 0 => self.play(),
            _ => {}
        }
        self.remember_selection(); self.offset = self.offset.min(self.selected); ScreenAction::None
    }
    fn selection(&self) -> std::ops::Range<usize> { self.cursor.min(self.anchor)..self.cursor.max(self.anchor) }
    pub fn selected_text(&self) -> Option<String> {
        if self.confirm { return None; }
        Some(self.text()[self.selection()].to_owned())
    }

    pub fn cut_selection(&mut self) {
        if self.confirm { return; }
        let range = self.selection();
        if range.is_empty() { return; }
        self.cursor = range.start;
        self.anchor = self.cursor;
        self.text_mut().replace_range(range, "");
        self.changed();
    }

    pub fn paste(&mut self, text: &str) {
        if self.confirm { return; }
        let range = self.selection();
        let mut left = 256usize.saturating_sub(self.text().encode_utf16().count() - self.text()[range.clone()].encode_utf16().count());
        let filtered: String = text.chars().filter(|c| !c.is_control()).take_while(|c| {
            if c.len_utf16() > left { return false; }
            left -= c.len_utf16();
            true
        }).collect();
        if filtered.is_empty() { return; }
        self.cursor = range.start + filtered.len();
        self.anchor = self.cursor;
        self.text_mut().replace_range(range, &filtered);
        self.changed();
    }

    pub fn ch(&mut self, c: char) {
        let range = self.selection();
        if !self.confirm && !c.is_control() && self.text().encode_utf16().count() - self.text()[range.clone()].encode_utf16().count() + c.len_utf16() <= 256 {
            self.cursor = range.start + c.len_utf8(); self.anchor = self.cursor;
            self.text_mut().replace_range(range, &c.to_string()); self.changed();
        }
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        if self.confirm {
            let row = super::locations::confirm_row(size);
            if in_rect(mouse, super::button_row(row, 2, 0)) { self.confirm = false; }
            else if in_rect(mouse, super::button_row(row, 2, 1)) { self.confirm = false; self.pending = Some(SoundOp::StopAll); }
            return ScreenAction::None;
        }
        let [left, top, width, bottom] = geometry(size);
        for i in 0..2 { if in_rect(mouse, super::button_row([left, top, width, 20.0], 2, i)) { self.tab(i == 1); return ScreenAction::None; } }
        for i in 1..=2 { if self.manual && in_rect(mouse, field_rect(left, bottom, width, i)) { if self.focus != i { self.focus(i); } if let Some(&(pos, _)) = self.search_positions.borrow().iter().min_by(|a, b| (a.1 - mouse[0]).abs().total_cmp(&(b.1 - mouse[0]).abs())) { self.cursor = pos; self.anchor = pos; } return ScreenAction::None; } }
        if in_rect(mouse, [left, top + 24.0, width, 20.0]) {
            if self.focus != 0 { self.focus(0); }
            if let Some(&(i, _)) = self.search_positions.borrow().iter().min_by(|a, b| (a.1 - mouse[0]).abs().total_cmp(&(b.1 - mouse[0]).abs())) { self.cursor = i; self.anchor = i; }
            return ScreenAction::None;
        }
        let cap = ((bottom - top - 138.0).max(1.0) / 24.0) as usize;
        let offset = self.offset.min(self.selected).max((self.selected + 1).saturating_sub(cap.max(1)));
        for row in 0..cap.min(self.filtered.len().saturating_sub(offset)) { if in_rect(mouse, [left, top + 48.0 + row as f32 * 24.0, width, 24.0]) { self.focus(0); self.selected = offset + row; self.remember_selection(); self.offset = offset; return ScreenAction::None; } }
        for i in 0..4 { if in_rect(mouse, super::button_row([left, bottom-98.0, width, 20.0], 4, i)) { self.focus(0); self.adjust(i < 2, if i % 2 == 0 { -0.1 } else { 0.1 }); return ScreenAction::None; } }
        for i in 0..3 { if in_rect(mouse, super::button_row([left, bottom-22.0, width, 20.0], 3, i)) { match i { 0 => self.play(), 1 => self.confirm = true, _ => return ScreenAction::Back } } }
        ScreenAction::None
    }
    pub fn scroll(&mut self, delta: f64) { if delta > 0.0 { self.selected = self.selected.saturating_sub(1); } else if delta < 0.0 { self.selected = (self.selected + 1).min(self.filtered.len().saturating_sub(1)); } self.remember_selection(); self.offset = self.offset.min(self.selected); }
    pub fn tick(&mut self) {}
    fn draw_search(&self, d: &mut dyn mod_api::DrawContext, r: [f32; 4], now: u64, field: usize) {
        let [x, y, w, h] = r;
        let text = match field { 1 => &self.volume_text, 2 => &self.pitch_text, _ => &self.query };
        let cursor = if self.focus == field { self.cursor } else { text.len() };
        d.fill(r, super::color(C::ButtonBackground));
        for edge in [[x,y,w,1.0], [x,y+h-1.0,w,1.0], [x,y,1.0,h], [x+w-1.0,y,1.0,h]] { d.fill(edge, super::color(C::Accent)); }
        let available = (w - 9.0).max(0.0);
        let mut start = cursor;
        for (i, _) in text[..cursor].char_indices().rev() { if d.text_width(&text[i..cursor]) > available { break; } start = i; }
        let mut end = cursor;
        for (i, c) in text[cursor..].char_indices() { let next = cursor + i + c.len_utf8(); if d.text_width(&text[start..next]) > available { break; } end = next; }
        let x_at = |d: &dyn mod_api::DrawContext, i: usize| x + 4.0 + d.text_width(&text[start..i]);
        if self.focus == field { let mut positions = self.search_positions.borrow_mut(); positions.clear();
        for i in text[start..end].char_indices().map(|(i, _)| start + i).chain(std::iter::once(end)) { positions.push((i, x_at(d, i))); } }
        let range = self.selection(); let a = range.start.max(start).min(end); let b = range.end.max(start).min(end);
        if self.focus == field && a < b { d.fill([x_at(d, a), y+4.0, x_at(d, b)-x_at(d, a), 12.0], super::color(C::Accent)); }
        d.text(&text[start..end], [x+4.0,y+6.0], super::color(C::Text), super::shadow());
        if self.focus == field && !self.confirm && now / 500 % 2 == 0 { d.fill([x_at(d, cursor), y+4.0, 1.0, 12.0], super::color(C::Text)); }
    }
    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let [left, top, width, bottom] = geometry(size);
        for (i, label) in [if self.manual { "Playing" } else { "[Playing]" }, if self.manual { "[Play sound]" } else { "Play sound" }].iter().enumerate() { button(d, super::button_row([left, top, width, 20.0], 2, i), label, mouse, (i == 1) == self.manual, true); }
        self.draw_search(d, [left, top+24.0, width, 20.0], now, 0);
        let cap = ((bottom - top - 138.0).max(1.0) / 24.0) as usize;
        let offset = self.offset.min(self.selected).max((self.selected + 1).saturating_sub(cap.max(1)));
        if d.push_clip([left, top+48.0, width, (bottom-top-138.0).max(1.0)]).is_ok() {
            for (row, &i) in self.filtered.iter().skip(offset).take(cap).enumerate() { button(d, [left+8.0, top+48.0+row as f32*24.0, (width-16.0).max(1.0), 20.0], if self.manual { &self.events[i] } else { &self.playing[i].name }, mouse, offset+row==self.selected, true); }
            let _ = d.pop_clip();
        }
        for (i, label) in ["Volume −", "Volume +", "Pitch −", "Pitch +"].iter().enumerate() { button(d, super::button_row([left,bottom-98.0,width,20.0],4,i), label, mouse, false, true); }
        if self.manual {
            for (i, label) in [(1, "Volume 0–1"), (2, "Pitch 0.5–2")] { let rect = field_rect(left, bottom, width, i); d.text(&super::fit(d, label, rect[2]), [rect[0], bottom-74.0], super::color(C::TextMuted), super::shadow()); self.draw_search(d, rect, now, i); }
        } else { d.text(&super::fit(d, "Spotlight previews only", width), [left, bottom-74.0], super::color(C::TextMuted), super::shadow()); }
        let invalid = self.manual && (number(&self.volume_text, 0.0, 1.0).is_none() || number(&self.pitch_text, 0.5, 2.0).is_none());
        let status = if invalid { "Volume 0–1; pitch 0.5–2 required".into() } else if self.status.is_empty() { format!("{} matches", self.filtered.len()) } else { self.status.clone() };
        d.text(&super::fit(d, &status, width), [left, bottom-36.0], super::color(C::Text), super::shadow());
        for (i, label) in [if self.manual { "Play preview (Enter)" } else { "Stop selected (Enter)" }, "Stop previews…", "Back (Esc)"].iter().enumerate() { button(d, super::button_row([left,bottom-22.0,width,20.0],3,i), label, mouse, false, i != 0 || !self.filtered.is_empty()); }
        if !self.confirm {
            for (row, &i) in self.filtered.iter().skip(offset).take(cap).enumerate() {
                let rect = [left+8.0, top+48.0+row as f32*24.0, (width-16.0).max(1.0), 20.0];
                if in_rect(mouse, rect) {
                    let label = if self.manual { &self.events[i] } else { &self.playing[i].name };
                    let _ = d.gui_tooltip(&[mod_api::Text::literal(label.clone())], mouse);
                    break;
                }
            }
        }
        if self.confirm {
            let row = super::locations::confirm_row(size);
            super::draw_panel(d, [row[0]-10.0, row[1]-72.0, row[2]+20.0, 120.0]);
            d.text("Stop previews?", [row[0], row[1]-62.0], super::color(C::Text), super::shadow());
            d.text(&super::fit(d, "Stops Spotlight previews only; other sounds are not affected.", row[2]), [row[0], row[1]-42.0], super::color(C::Text), super::shadow());
            for (i, label) in ["Cancel", "Stop previews"].iter().enumerate() { button(d, super::button_row(row, 2, i), label, mouse, i == 0, true); }
            d.text("Ctrl+Enter Confirm · Esc Cancel", [row[0], row[1]+24.0], super::color(C::TextMuted), super::shadow());
        }
    }
}
fn number(text: &str, min: f32, max: f32) -> Option<f32> { text.trim().parse::<f32>().ok().filter(|v| v.is_finite() && (min..=max).contains(v)) }
fn field_rect(left: f32, bottom: f32, width: f32, field: usize) -> [f32; 4] { [left + if field == 2 { width / 2.0 } else { 0.0 }, bottom - 62.0, (width / 2.0 - 4.0).max(1.0), 20.0] }
fn geometry(size: [f32; 2]) -> [f32; 4] { let w = (size[0]-16.0).max(1.0).min(760.0); let top = ((size[1]-430.0)/2.0).max(4.0); [(size[0]-w)/2.0, top, w, (size[1]-4.0).min(top+430.0)] }

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn runtime_catalog_refresh_preserves_query_and_registry_ids() {
        let mut s = SoundScreen::new(vec!["pack:music.custom".into(), "pack:music.custom".into()]);
        assert_eq!(s.events.len(), 1);
        s.tab(true);
        s.paste("custom");
        s.sync_catalog(vec!["pack:music.custom_two".into(), "minecraft:music.menu".into()]);
        assert_eq!(s.query, "custom");
        assert_eq!(s.filtered.len(), 1);
        s.play();
        assert!(matches!(s.pending.take(), Some(SoundOp::Play(id)) if id == "pack:music.custom_two"));
        s.sync_catalog(vec![]);
        s.play();
        assert!(s.pending.is_none());
    }

    #[test]
    fn search_clipboard_replaces_selection_and_respects_confirmation() {
        let mut s = SoundScreen::new(vec![]);
        s.paste("a😀b");
        s.key("key.keyboard.left", 0);
        s.key("key.keyboard.left", 1);
        assert_eq!(s.selected_text().as_deref(), Some("😀"));
        s.cut_selection();
        assert_eq!(s.query, "ab");
        s.confirm = true;
        s.paste("c");
        assert_eq!(s.query, "ab");
        assert_eq!(s.selected_text(), None);
    }

    #[test]
    fn draw_uses_theme_for_search_and_confirmation() {
        let mut theme = crate::themes::Theme::default();
        theme.colors.insert(C::ButtonBackground, 0xFF112233);
        theme.colors.insert(C::Accent, 0xFF445566);
        theme.colors.insert(C::Text, 0xFF123456);
        theme.colors.insert(C::TextMuted, 0xFF654321);
        let mut s = SoundScreen::new(vec!["minecraft:pig".into()]);
        s.confirm = true;
        let mut d = crate::screens::mock::MockDraw::default();
        let size = [800.0, 600.0];
        super::super::with_theme(&theme, || s.draw(&mut d, size, [-1.0, -1.0], 0));
        let [left, top, width, _] = geometry(size);
        assert!(d.fills.contains(&([left, top + 24.0, width, 20.0], 0xFF112233)));
        assert!(d.fills.contains(&([left, top + 24.0, width, 1.0], 0xFF445566)));
        assert!(d.texts.iter().any(|(t, _, c)| t == "Stop previews?" && *c == 0xFF123456));
        assert!(d.texts.iter().any(|(t, _, c)| t.starts_with("Ctrl+Enter") && *c == 0xFF654321));
    }
    #[test]
    fn selection_survives_filter_and_tab_changes() {
        let mut s = SoundScreen::new(vec!["minecraft:pig".into(), "minecraft:pig.ambient".into(), "minecraft:cow".into()]);
        s.tab(true);
        s.selected = s.filtered.iter().position(|&i| s.events[i] == "minecraft:pig.ambient").unwrap();
        s.remember_selection();
        for c in "pig".chars() { s.ch(c); }
        assert_eq!(s.events[s.filtered[s.selected]], "minecraft:pig.ambient");
        s.tab(false); s.tab(true);
        assert_eq!(s.query, "pig");
        assert_eq!(s.events[s.filtered[s.selected]], "minecraft:pig.ambient");
        for c in "zzzzz".chars() { s.ch(c); }
        assert!(s.filtered.is_empty());
        for _ in 0..5 { s.key("key.keyboard.backspace", 0); }
        assert_eq!(s.selected, 0);
    }
    #[test]
    fn unicode_edit_selection_and_mouse() {
        let mut s = SoundScreen::new(vec![]);
        for c in "a😀éz".chars() { s.ch(c); }
        s.key("key.keyboard.left", 0);
        s.key("key.keyboard.left", 1);
        s.ch('中');
        assert_eq!(s.query, "a😀中z");
        s.key("key.keyboard.backspace", 0);
        s.key("key.keyboard.delete", 0);
        assert_eq!(s.query, "a😀");
        let mut d = crate::screens::mock::MockDraw::default();
        let size = [800.0, 600.0];
        s.draw(&mut d, size, [-1.0, -1.0], 0);
        let (index, x) = s.search_positions.borrow()[1];
        let [_, top, _, _] = geometry(size);
        s.click([x, top + 30.0], size);
        assert_eq!(s.cursor, index);
        s.ch('猫');
        assert_eq!(s.query, "a猫😀");
        s.tab(true); s.tab(false);
        assert_eq!(s.cursor, s.query.len());
    }
    #[test]
    fn preview_controls_and_selection() {
        let mut s = SoundScreen::new(vec![]);
        s.sync_playing(vec![PlayingSound { id: 4, name: "pig".into() }, PlayingSound { id: 8, name: "cow".into() }]);
        s.selected = s.filtered.iter().position(|&i| s.playing[i].id == 8).unwrap();
        s.sync_playing(vec![PlayingSound { id: 8, name: "cow".into() }, PlayingSound { id: 4, name: "pig".into() }]);
        assert_eq!(s.playing[s.filtered[s.selected]].id, 8);
        s.adjust(false, 0.1);
        assert!(matches!(s.pending_control.take(), Some(SoundControl::Pitch(8, p)) if (p - 1.1).abs() < 0.001));
        s.key("key.keyboard.enter", 0);
        assert!(matches!(s.pending_control.take(), Some(SoundControl::Stop(8))));
        s.tab(true); s.adjust(true, -0.1);
        assert!((s.volume - 0.9).abs() < 0.001);
        assert!(s.pending_control.is_none());
    }
    #[test]
    fn numeric_fields_validate_and_keep_focus() {
        let mut s = SoundScreen::new(vec!["pig".into()]);
        s.tab(true);
        s.key("key.keyboard.tab", 0);
        s.anchor = 0; s.paste("NaN");
        s.key("key.keyboard.enter", 0);
        assert!(s.pending.is_none());
        s.play(); assert!(s.pending.is_none());
        s.anchor = 0; s.paste("0.25");
        s.key("key.keyboard.tab", 0);
        s.anchor = 0; s.paste("2.1"); s.play(); assert!(s.pending.is_none());
        s.anchor = 0; s.paste("1.5"); s.play();
        assert!(matches!(s.pending, Some(SoundOp::Play(_))));
        assert_eq!((s.volume, s.pitch), (0.25, 1.5));
        s.tab(false); s.tab(true);
        assert_eq!((&*s.volume_text, &*s.pitch_text), ("0.25", "1.5"));
        let mut d = crate::screens::mock::MockDraw::default();
        s.draw(&mut d, [800.0, 600.0], [-1.0, -1.0], 0);
    }
    #[test]
    fn filter_play_and_confirm() {
        let mut s = SoundScreen::new(vec!["minecraft:block.stone.break".into(), "minecraft:entity.pig.ambient".into()]);
        s.tab(true); for c in "pig".chars() { s.ch(c); } assert_eq!(s.filtered.len(), 1);
        s.key("key.keyboard.enter", 0); assert!(matches!(s.pending.take(), Some(SoundOp::Play(ref id)) if id == "minecraft:entity.pig.ambient"));
        s.confirm = true; s.key("key.keyboard.escape", 0); assert!(s.pending.is_none());
        s.confirm = true; s.key("key.keyboard.enter", 2); assert!(matches!(s.pending, Some(SoundOp::StopAll)));
    }
}
