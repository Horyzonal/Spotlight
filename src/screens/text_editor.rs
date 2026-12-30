//! Text editor. Clipboard access is performed by the coordinator during input hooks.
use super::{button, button_row, draw_panel, fit, in_rect, panel_rect, screen_bg, ScreenAction, ACCENT, BTN, MUTED, TEXT};

type Rect = [f32; 4];
const MODE: usize = 3;
const PASTE: usize = 4;
const STOPS: usize = 5;
const MOVE: usize = 6;
const STYLE: usize = 10;
const PREVIEW: usize = 15;
const COPY: usize = 16;
const ITEM: usize = 19;
const BACK: usize = 23;
const LINE: f32 = 10.0;
const UNAVAILABLE: &str = "Item edits unavailable: no safe held-slot replacement API";

struct Layout {
    panel: Rect,
    form: Rect,
    controls: [Rect; BACK + 1],
    max_scroll: f32,
}

impl Layout {
    fn new(size: [f32; 2]) -> Self {
        let panel = panel_rect(size, 620.0, 580.0);
        let [x, y, w, h] = panel;
        let width = (w - 20.0).max(1.0);
        let form = [x + 8.0, y + 24.0, width, (h - 70.0).max(1.0)];
        let mut controls = [[0.0; 4]; BACK + 1];
        let columns = (((width + 4.0) / 124.0) as usize).clamp(1, 3);
        let mut top = form[1];
        for (start, count, height) in [(0, 1, 60.0), (1, 1, 20.0), (2, 1, 20.0), (MODE, 2, 20.0),
            (STOPS, 1, 24.0), (MOVE, 4, 20.0), (STYLE, 5, 20.0), (PREVIEW, 1, 72.0), (COPY, 3, 20.0), (ITEM, 4, 20.0)] {
            if start == PREVIEW || start == ITEM { top += 14.0; }
            let cols = columns.min(count);
            for i in 0..count {
                controls[start + i] = button_row([form[0], top + (i / cols) as f32 * (height + 4.0), width, height], cols, i % cols);
            }
            top += count.div_ceil(cols) as f32 * (height + 4.0) + 2.0;
        }
        controls[BACK] = [x + 8.0, y + h - 26.0, width, 20.0];
        Self { panel, form, controls, max_scroll: (top - form[1] - form[3]).max(0.0) }
    }

    fn rect(&self, i: usize, scroll: f32) -> Rect {
        let mut r = self.controls[i];
        if i != BACK { r[1] -= scroll.min(self.max_scroll); }
        r
    }
}

fn rgb(token: &str) -> Option<u32> {
    let hex = token.strip_prefix('#').unwrap_or(token);
    if hex.len() != 6 || !hex.bytes().all(|c| c.is_ascii_hexdigit()) { return None; }
    u32::from_str_radix(hex, 16).ok()
}

fn scrollbar(d: &mut dyn mod_api::DrawContext, [x,y,w,h]: Rect, offset: f32, max: f32) {
    if max <= 0.0 { return; }
    let thumb = (h * h / (h + max)).max(5.0).min(h);
    d.fill([x + w - 2.0, y + (h - thumb) * offset / max, 2.0, thumb], ACCENT);
}

pub struct TextEditorScreen {
    text: String,
    colors: String,
    custom: String,
    mode: usize,
    selected_stop: usize,
    styles: [bool; 5],
    focus: usize,
    status: String,
    pub pending_clipboard: Option<String>,
    pub pending_paste: bool,
    replace_paste: bool,
    paste_focus: usize,
    cursors: [(usize, usize); 3],
    cut: Option<(usize, (usize, usize))>,
    scroll_y: f32,
    reveal: bool,
    last_size: [f32; 2],
    last_mouse: [f32; 2],
    preview_y: f32,
    preview_max: f32,
    drag_start: Option<f32>,
}

impl TextEditorScreen {
    pub fn new() -> Self {
        Self { text: String::new(), colors: "#FF6699, #6699FF".into(), custom: "<#{color}>{text}".into(), mode: 1, selected_stop: 0, styles: [false; 5], focus: 0, status: String::new(), pending_clipboard: None, pending_paste: false, replace_paste: false, paste_focus: 0, cut: None, scroll_y: 0.0, reveal: true, last_size: [0.0; 2], last_mouse: [0.0; 2], preview_y: 0.0, preview_max: 0.0, drag_start: None, cursors: [(0, 0), ("#FF6699, #6699FF".len(), "#FF6699, #6699FF".len()), ("<#{color}>{text}".len(), "<#{color}>{text}".len())] }
    }

    fn field(&mut self) -> &mut String {
        match self.focus { 1 => &mut self.colors, 2 => &mut self.custom, _ => &mut self.text }
    }

    fn selection(&self) -> (usize, usize) {
        let field = match self.focus { 1 => &self.colors, 2 => &self.custom, _ => &self.text };
        let (mut a, mut b) = self.cursors[self.focus];
        a = a.min(field.len()); b = b.min(field.len());
        while !field.is_char_boundary(a) { a -= 1; }
        while !field.is_char_boundary(b) { b -= 1; }
        (a.min(b), a.max(b))
    }

    fn insert(&mut self, value: &str) -> bool {
        let (a, b) = self.selection();
        let limit = if self.focus == 0 { 32768 } else { 2048 };
        let field = self.field();
        if field.encode_utf16().count() - field[a..b].encode_utf16().count() + value.encode_utf16().count() > limit { return false; }
        field.replace_range(a..b, value);
        self.cursors[self.focus] = (a + value.len(), a + value.len());
        self.cut = None;
        self.status.clear();
        self.reveal = true;
        if self.focus == 0 { self.preview_y = 0.0; }
        if self.focus == 1 { self.selected_stop = self.selected_stop.min(self.stop_tokens().len().saturating_sub(1)); }
        true
    }

    pub fn paste(&mut self, value: Option<String>) {
        let focus = self.focus;
        self.focus = self.paste_focus;
        match value {
            Some(value) if !value.contains('\0') && value.encode_utf16().count() <= 32768 && (self.focus == 0 || !value.chars().any(char::is_control)) => {
                if self.replace_paste { let len = self.field().len(); self.cursors[self.focus] = (0, len); }
                if self.insert(&value) { self.status = "Pasted clipboard".into(); }
                else { self.status = "Clipboard exceeds draft limit".into(); }
            }
            Some(_) => self.status = "Invalid or oversized clipboard".into(),
            None => self.status = "Clipboard unavailable".into(),
        }
        self.replace_paste = false;
        self.focus = focus;
    }

    fn stop_tokens(&self) -> Vec<&str> {
        self.colors.split(|c: char| c == ',' || c.is_whitespace()).filter(|s| !s.is_empty()).collect()
    }

    fn stop_action(&mut self, action: usize) {
        let mut stops: Vec<String> = self.stop_tokens().iter().map(|s| (*s).to_owned()).collect();
        if self.parsed_colors().is_err() { return; }
        let i = self.selected_stop.min(stops.len() - 1);
        match action {
            0 if i > 0 => { stops.swap(i, i - 1); self.selected_stop = i - 1; }
            1 if i + 1 < stops.len() => { stops.swap(i, i + 1); self.selected_stop = i + 1; }
            2 if stops.len() < 16 => {
                let (Some(a), Some(b)) = (rgb(&stops[i]), rgb(&stops[(i + 1).min(stops.len() - 1)])) else { return; };
                let color = [16, 8, 0].iter().fold(0, |v, shift| v | (((((a >> shift) & 255) + ((b >> shift) & 255) + 1) / 2) << shift));
                stops.insert(i + 1, format!("#{color:06X}")); self.selected_stop = i + 1;
            }
            3 if stops.len() > if self.mode == 1 { 2 } else { 1 } => { stops.remove(i); self.selected_stop = i.min(stops.len() - 1); }
            _ => return,
        }
        self.status.clear();
        self.cut = None;
        self.colors = stops.join(", ");
        self.cursors[1] = (self.colors.len(), self.colors.len());
    }

    fn parsed_colors(&self) -> Result<Vec<u32>, &'static str> {
        let value = self.colors.trim();
        let tokens = self.stop_tokens();
        if tokens.is_empty() || tokens.len() > 16 || value.starts_with(',') || value.ends_with(',') { return Err("Expected 1–16 RGB colors"); }
        tokens.into_iter().map(rgb).collect::<Option<_>>().ok_or("Expected six-digit RGB colors")
    }

    fn preview(&mut self, d: &mut dyn mod_api::DrawContext, rect: Rect, runs: &[(String, u32)]) {
        let [left, top, width, height] = rect;
        let mut glyphs = Vec::new();
        let mut widths = std::collections::HashMap::new();
        let (mut x, mut y) = (0.0, 0.0);
        for (text, color) in runs {
            for c in text.chars() {
                if c == '\n' { x = 0.0; y += LINE; continue; }
                if c == '\r' { continue; }
                let advance = *widths.entry(c).or_insert_with(|| d.text_width(c.encode_utf8(&mut [0; 4]))) + if self.styles[0] { 1.0 } else { 0.0 };
                if x > 0.0 && x + advance > width - 12.0 { x = 0.0; y += LINE; }
                glyphs.push((c, *color, x, y));
                x += advance;
            }
        }
        self.preview_max = (y + LINE + 8.0 - height).max(0.0);
        self.preview_y = self.preview_y.min(self.preview_max);
        if d.push_clip(rect).is_err() { return; }
        let mut draws = Vec::new();
        for (c, color, x, y) in glyphs {
            let y = top + 4.0 + y - self.preview_y;
            if y + LINE <= top || y >= top + height { continue; }
            let mut glyph = mod_api::Text::literal(c.to_string());
            glyph.style.color = Some(format!("#{color:06X}"));
            glyph.style.bold = Some(self.styles[0]); glyph.style.italic = Some(self.styles[1]);
            glyph.style.underlined = Some(self.styles[2]); glyph.style.strikethrough = Some(self.styles[3]);
            glyph.style.obfuscated = Some(self.styles[4]);
            draws.push(mod_api::GuiDraw::Text { text: glyph, x: (left + 4.0 + x) as i32, y: y as i32, color: 0xffffffff, shadow: false });
        }
        if !draws.is_empty() && d.gui_paint(&draws).is_err() { self.status = "Styled preview unavailable".into(); }
        scrollbar(d, rect, self.preview_y, self.preview_max);
        let _ = d.pop_clip();
    }

    fn runs(&self) -> Result<Vec<(String, u32)>, &'static str> {
        if self.text.contains('\0') || self.text.chars().count() > 4096 || self.text.encode_utf16().count() > 8192 { return Err("Text exceeds limits or contains NUL"); }
        let colors = self.parsed_colors()?;
        if self.mode == 1 && colors.len() < 2 { return Err("Gradient needs at least two colors"); }
        let chars: Vec<_> = self.text.chars().collect();
        let mut runs: Vec<(String, u32)> = Vec::new();
        for (i, c) in chars.iter().enumerate() {
            let color = match self.mode {
                0 => colors[0],
                1 => {
                    let pos = if chars.len() < 2 { 0.0 } else { i as f64 * (colors.len() - 1) as f64 / (chars.len() - 1) as f64 };
                    let n = (pos as usize).min(colors.len() - 2);
                    let f = pos - n as f64;
                    [16, 8, 0].iter().fold(0, |acc, shift| {
                        let a = ((colors[n] >> shift) & 255) as f64;
                        let b = ((colors[n + 1] >> shift) & 255) as f64;
                        acc | (((a + (b - a) * f).round() as u32) << shift)
                    })
                }
                2 => {
                    let sector = i as f64 * 6.0 / chars.len() as f64;
                    let rising = ((sector.fract()) * 255.0).round() as u32;
                    let falling = 255 - rising;
                    match sector as usize { 0 => 0xff0000 | rising << 8, 1 => falling << 16 | 0xff00, 2 => 0xff00 | rising, 3 => falling << 8 | 0xff, 4 => rising << 16 | 0xff, _ => 0xff0000 | falling }
                }
                _ => colors[i % colors.len()],
            };
            if let Some((text, _)) = runs.last_mut().filter(|(_, previous)| *previous == color) { text.push(*c); }
            else { runs.push((c.to_string(), color)); }
        }
        Ok(runs)
    }

    fn export(&mut self, kind: usize) {
        let runs = match self.runs() { Ok(r) => r, Err(e) => { self.status = e.into(); return; } };
        let value = match kind {
            0 => {
                let mut obj = serde_json::json!({"text":"", "bold":self.styles[0], "italic":self.styles[1], "underlined":self.styles[2], "strikethrough":self.styles[3], "obfuscated":self.styles[4]});
                if !runs.is_empty() { obj["extra"] = runs.iter().map(|(text, color)| serde_json::json!({"text":text, "color":format!("#{color:06X}")})).collect(); }
                obj.to_string()
            }
            1 => {
                let mut out = String::new();
                for (text, color) in &runs {
                    let hex = format!("{color:06X}");
                    let mut rest = self.custom.as_str();
                    while !rest.is_empty() {
                        if let Some(s) = rest.strip_prefix("{text}") { out.push_str(text); rest = s; }
                        else if let Some(s) = rest.strip_prefix("{color}") { out.push_str(&hex); rest = s; }
                        else if let Some(s) = rest.strip_prefix("{hex}") { out.push('#'); out.push_str(&hex); rest = s; }
                        else { let c = rest.chars().next().unwrap(); out.push(c); rest = &rest[c.len_utf8()..]; }
                    }
                }
                out
            }
            _ => {
                let mut out = String::new();
                for (text, color) in &runs {
                    out.push_str("§x");
                    for c in format!("{color:06X}").chars() { out.push('§'); out.push(c); }
                    for (index, code) in [(4, 'k'), (0, 'l'), (3, 'm'), (2, 'n'), (1, 'o')] { if self.styles[index] { out.push('§'); out.push(code); } }
                    out.push_str(text);
                }
                if !runs.is_empty() { out.push_str("§r"); }
                out
            }
        };
        self.cut = None;
        self.pending_clipboard = Some(value);
    }

    pub fn clipboard_result(&mut self, success: bool) {
        if let Some((focus, selection)) = self.cut.take() {
            if success && self.focus == focus && self.selection() == selection { self.insert(""); }
        }
        self.status = if success { "Copied to clipboard" } else { "Clipboard unavailable; not copied" }.into();
    }
    fn word_boundary(field: &str, cursor: usize, backwards: bool) -> usize {
        if backwards {
            let prefix = &field[..cursor];
            let end = prefix.trim_end_matches(char::is_whitespace).len();
            prefix[..end].match_indices(char::is_whitespace).next_back().map_or(0, |(i, space)| i + space.len())
        } else {
            let suffix = &field[cursor..];
            let end = suffix.find(char::is_whitespace).unwrap_or(suffix.len());
            cursor + end + (suffix[end..].len() - suffix[end..].trim_start_matches(char::is_whitespace).len())
        }
    }
    fn edit_stop(&mut self) {
        if self.parsed_colors().is_err() { return; }
        let tokens = self.stop_tokens();
        let Some(token) = tokens.get(self.selected_stop) else { return };
        let start = token.as_ptr() as usize - self.colors.as_ptr() as usize;
        self.cursors[1] = (start + token.len(), start);
        self.focus = 1;
        self.reveal = true;
    }

    fn activate(&mut self) -> ScreenAction {
        match self.focus {
            MODE => { self.mode = (self.mode + 1) % 4; self.status.clear(); }
            PASTE => { self.focus = 0; self.paste_focus = 0; self.replace_paste = true; self.pending_paste = true; }
            STOPS => self.edit_stop(),
            MOVE..STYLE => self.stop_action(self.focus - MOVE),
            STYLE..PREVIEW => { self.styles[self.focus - STYLE] ^= true; self.status.clear(); }
            PREVIEW => {}
            COPY..ITEM => self.export(self.focus - COPY),
            BACK => return ScreenAction::Back,
            _ => {}
        }
        ScreenAction::None
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let enter = matches!(key, "key.keyboard.enter" | "key.keyboard.keypad.enter");
        let primary = matches!(modifiers & 15, 2 | 8);
        if key == "key.keyboard.escape" { return ScreenAction::Back; }
        if key == "key.keyboard.tab" {
            let backwards = modifiers & 1 != 0;
            loop {
                self.focus = if backwards { (self.focus + BACK) % (BACK + 1) } else { (self.focus + 1) % (BACK + 1) };
                if !(ITEM..BACK).contains(&self.focus) { break; }
            }
            self.reveal = true;
            return ScreenAction::None;
        }
        if enter && primary { self.export(0); return ScreenAction::None; }
        if self.focus == PREVIEW {
            self.reveal = true;
            let delta = match key {
                "key.keyboard.home" => -self.preview_max, "key.keyboard.end" => self.preview_max,
                "key.keyboard.up" => -LINE, "key.keyboard.down" => LINE,
                "key.keyboard.page.up" => -60.0, "key.keyboard.page.down" => 60.0,
                _ => 0.0,
            };
            self.preview_y = (self.preview_y + delta).clamp(0.0, self.preview_max);
        }
        if self.focus == STOPS && modifiers & 14 == 0 && self.parsed_colors().is_ok() {
            let last = self.stop_tokens().len() - 1;
            match key {
                "key.keyboard.left" | "key.keyboard.right" if modifiers & 1 != 0 => self.stop_action(usize::from(key.ends_with("right"))),
                "key.keyboard.left" => self.selected_stop = self.selected_stop.saturating_sub(1),
                "key.keyboard.right" => self.selected_stop = (self.selected_stop + 1).min(last),
                "key.keyboard.delete" | "key.keyboard.backspace" => self.stop_action(3),
                _ => {}
            }
        }
        if self.focus >= MODE {
            if (enter || key == "key.keyboard.space") && modifiers & 15 == 0 { return self.activate(); }
            return ScreenAction::None;
        }
        self.reveal = true;
        match key {
            "key.keyboard.v" if primary => { self.paste_focus = self.focus; self.replace_paste = false; self.pending_paste = true; },
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if self.focus == 0 => self.ch('\n'),
            "key.keyboard.a" if modifiers & (2 | 8) != 0 => { let len = self.field().len(); self.cursors[self.focus] = (len, 0); },
            "key.keyboard.c" | "key.keyboard.x" if modifiers & (2 | 8) != 0 => {
                let (a, b) = self.selection();
                if a != b { self.pending_clipboard = Some(self.field()[a..b].to_owned()); self.cut = key.ends_with(".x").then_some((self.focus, (a, b))); }
            },
            "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.home" | "key.keyboard.end" | "key.keyboard.up" | "key.keyboard.down" => {
                let (a, b) = self.selection();
                let cursor = self.cursors[self.focus].0.clamp(a, b);
                let field = self.field();
                let line_start = field[..cursor].rfind('\n').map_or(0, |i| i + 1);
                let line_end = field[cursor..].find('\n').map_or(field.len(), |i| cursor + i);
                let next = match key {
                    "key.keyboard.left" if a != b && modifiers & 1 == 0 => a,
                    "key.keyboard.right" if a != b && modifiers & 1 == 0 => b,
                    "key.keyboard.left" if modifiers & (2 | 8) != 0 => Self::word_boundary(field, cursor, true),
                    "key.keyboard.right" if modifiers & (2 | 8) != 0 => Self::word_boundary(field, cursor, false),
                    "key.keyboard.left" => field[..cursor].char_indices().last().map_or(0, |(i, _)| i),
                    "key.keyboard.right" => cursor + field[cursor..].chars().next().map_or(0, char::len_utf8),
                    "key.keyboard.home" => if modifiers & (2 | 8) != 0 { 0 } else { line_start },
                    "key.keyboard.end" => if modifiers & (2 | 8) != 0 { field.len() } else { line_end },
                    _ => {
                        let column = field[line_start..cursor].chars().count();
                        let target = if key.ends_with(".up") { if line_start == 0 { None } else { Some((field[..line_start - 1].rfind('\n').map_or(0, |i| i + 1), line_start - 1)) } } else if line_end == field.len() { None } else { let start = line_end + 1; Some((start, field[start..].find('\n').map_or(field.len(), |i| start + i))) };
                        target.map_or(cursor, |(start, end)| field[start..end].char_indices().nth(column).map_or(end, |(i, _)| start + i))
                    }
                };
                let anchor = if modifiers & 1 != 0 { self.cursors[self.focus].1 } else { next };
                self.cursors[self.focus] = (next, anchor);
            },
            "key.keyboard.backspace" | "key.keyboard.delete" => {
                let (a, b) = self.selection();
                if a == b {
                    let field = self.field();
                    let backwards = key.ends_with(".backspace");
                    let other = if modifiers & (2 | 8) != 0 { Self::word_boundary(field, a, backwards) } else if backwards { field[..a].char_indices().last().map_or(0, |(i, _)| i) } else { a + field[a..].chars().next().map_or(0, char::len_utf8) };
                    self.cursors[self.focus] = (a, other);
                }
                self.insert("");
            },
            _ => {}
        }
        ScreenAction::None
    }
    pub fn ch(&mut self, c: char) {
        if self.focus == STOPS && c == '+' { self.stop_action(2); }
        if self.focus >= MODE || c == '\0' || (c.is_control() && !(c == '\n' && self.focus == 0)) { return; }
        self.insert(c.encode_utf8(&mut [0; 4]));
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let layout = Layout::new(size);
        self.drag_start = None;
        if in_rect(mouse, layout.controls[BACK]) { return ScreenAction::Back; }
        if !in_rect(mouse, layout.form) { return ScreenAction::None; }
        for i in 0..BACK {
            let r = layout.rect(i, self.scroll_y);
            if !in_rect(mouse, r) { continue; }
            if i >= ITEM { self.status = UNAVAILABLE.into(); return ScreenAction::None; }
            if i == STOPS {
                let Ok(colors) = self.parsed_colors() else { return ScreenAction::None };
                self.selected_stop = stop_index(mouse[0], r, colors.len());
                self.drag_start = Some(mouse[0]);
            }
            self.focus = i;
            self.reveal = true;
            return self.activate();
        }
        ScreenAction::None
    }

    pub fn drag(&mut self, mouse: [f32; 2], size: [f32; 2]) {
        let Some(start) = self.drag_start else { return };
        if (mouse[0] - start).abs() < 4.0 { return; }
        let Ok(colors) = self.parsed_colors() else { return };
        let r = Layout::new(size).rect(STOPS, self.scroll_y);
        let target = stop_index(mouse[0], r, colors.len());
        self.focus = STOPS;
        for _ in 0..self.selected_stop.abs_diff(target) { self.stop_action(usize::from(target > self.selected_stop)); }
        self.drag_start = Some(mouse[0]);
    }

    pub fn release(&mut self) { self.drag_start = None; }

    pub fn scroll_at(&mut self, delta: f64, mouse: [f32; 2], size: [f32; 2]) {
        if !delta.is_finite() || delta == 0.0 { return; }
        let layout = Layout::new(size);
        if !in_rect(mouse, layout.form) { return; }
        self.reveal = false;
        self.last_size = size;
        let step = -delta as f32;
        if in_rect(mouse, layout.rect(PREVIEW, self.scroll_y)) {
            let before = self.preview_y;
            self.preview_y = (before + step * LINE).clamp(0.0, self.preview_max);
            if self.preview_y != before { return; }
        }
        self.scroll_y = (self.scroll_y + step * 24.0).clamp(0.0, layout.max_scroll);
    }

    pub fn scroll(&mut self, delta: f64) {
        self.scroll_at(delta, self.last_mouse, self.last_size);
    }

    pub fn tick(&mut self) {}

    fn draw_field(&self, d: &mut dyn mod_api::DrawContext, i: usize, r: Rect, now: u64) {
        let (name, value) = [("Text", &self.text), ("Colors", &self.colors), ("Custom", &self.custom)][i];
        let focused = self.focus == i;
        d.fill(r, BTN);
        if focused { d.fill([r[0], r[1], r[2], 1.0], ACCENT); }
        let (cursor, anchor) = self.cursors[i];
        let cursor = value.floor_char_boundary(cursor.min(value.len()));
        let anchor = value.floor_char_boundary(anchor.min(value.len()));
        let [x, y, w, h] = r;
        let label = format!("{name}: ");
        d.text(&label, [x + 4.0, y + 5.0], MUTED, false);
        let left = x + 4.0 + d.text_width(&label);
        let available = (x + w - left - 5.0).max(1.0);
        let cap = ((h - 8.0) / LINE) as usize;
        let mut lines = Vec::new();
        let mut widths = std::collections::HashMap::new();
        let (mut start, mut width) = (0, 0.0);
        for (index, c) in value.char_indices() {
            let advance = *widths.entry(c).or_insert_with(|| d.text_width(c.encode_utf8(&mut [0; 4])));
            if c == '\n' || (width > 0.0 && width + advance > available) {
                if (!focused && lines.len() + 1 == cap) || (focused && index > cursor && lines.len() >= cap) {
                    lines.push((start, index));
                    break;
                }
                lines.push((start, index));
                start = index + usize::from(c == '\n');
                width = 0.0;
            }
            if c != '\n' { width += advance; }
        }
        if lines.last().is_none_or(|&(a, _)| a != start) { lines.push((start, value.len())); }
        let active = lines.partition_point(|(a, _)| *a <= cursor) - 1;
        let first = if focused { (active + 1).saturating_sub(cap) } else { 0 };
        for (j, &(a, b)) in lines.iter().enumerate().skip(first).take(cap) {
            let top = y + 5.0 + (j - first) as f32 * LINE;
            let at = |index: usize| left + d.text_width(&value[a..index.clamp(a, b)]);
            let (lo, hi) = (at(anchor.min(cursor)), at(anchor.max(cursor)));
            let caret = at(cursor);
            if focused && hi > lo { d.fill([lo, top - 1.0, hi - lo, LINE], super::BTN_HOT); }
            d.text(&value[a..b], [left, top], TEXT, false);
            if focused && j == active && now / 500 % 2 == 0 { d.fill([caret, top - 1.0, 1.0, LINE], TEXT); }
        }
    }

    pub fn draw(&mut self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now: u64) {
        let layout = Layout::new(size);
        let [x,y,w,h] = layout.panel;
        let form = layout.form;
        if (self.reveal || self.last_size != size) && self.focus != BACK {
            let r = layout.controls[self.focus];
            let top = r[1] - form[1];
            self.scroll_y = self.scroll_y.min(top).max(top + r[3] - form[3]);
        }
        self.reveal = false;
        self.last_size = size;
        self.last_mouse = mouse;
        self.scroll_y = self.scroll_y.clamp(0.0, layout.max_scroll);
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        draw_panel(d, layout.panel);
        let heading = fit(d, "Text editor · Tab / Shift+Tab: navigate · Ctrl/Cmd+Enter: copy JSON", w - 16.0);
        d.text(&heading, [x + 8.0, y + 8.0], TEXT, false);
        let runs = self.runs();
        if runs.is_err() { self.preview_max = 0.0; self.preview_y = 0.0; }
        let stops = self.parsed_colors().unwrap_or_default();
        if d.push_clip(form).is_ok() {
            let mouse = if in_rect(mouse, form) { mouse } else { [-1.0; 2] };
            for i in 0..BACK {
                let r = layout.rect(i, self.scroll_y);
                if r[1] + r[3] <= form[1] || r[1] - 14.0 >= form[1] + form[3] { continue; }
                if i == PREVIEW || i == ITEM {
                    let label = fit(d, if i == ITEM { UNAVAILABLE } else { "Live preview · scroll or Page Up / Down" }, form[2]);
                    d.text(&label, [r[0], r[1] - 12.0], MUTED, false);
                }
                if r[1] >= form[1] + form[3] { continue; }
                let focus = self.focus == i;
                match i {
                    0..MODE => self.draw_field(d, i, r, now),
                    MODE => button(d, r, &["Mode: SOLID", "Mode: GRADIENT", "Mode: RAINBOW", "Mode: INTERLEAVED"][self.mode], mouse, focus, true),
                    PASTE => button(d, r, "Paste input", mouse, focus, true),
                    STOPS => {
                        d.fill(r, BTN);
                        for (j, color) in stops.iter().enumerate() {
                            let tile = button_row(r, stops.len(), j);
                            d.fill(tile, 0xff000000 | color);
                            if j == self.selected_stop { d.fill([tile[0], tile[1] + tile[3] - 3.0, tile[2], 3.0], TEXT); }
                            if tile[2] > 52.0 { d.text(&format!("#{color:06X}"), [tile[0]+3.0, tile[1]+7.0], TEXT, true); }
                        }
                        if focus { d.fill([r[0], r[1], r[2], 2.0], ACCENT); }
                    }
                    MOVE..STYLE => {
                        let j = i - MOVE;
                        let enabled = !stops.is_empty() && [self.selected_stop > 0, self.selected_stop + 1 < stops.len(), stops.len() < 16, stops.len() > if self.mode == 1 { 2 } else { 1 }][j];
                        button(d, r, ["Move left", "Move right", "Add stop", "Remove stop"][j], mouse, focus, enabled);
                    }
                    STYLE..PREVIEW => {
                        let j = i - STYLE;
                        let name = ["Bold", "Italic", "Underline", "Strike", "Obfuscated"][j];
                        button(d, r, &format!("{name}: {}", if self.styles[j] { "ON" } else { "OFF" }), mouse, focus, true);
                    }
                    PREVIEW => {
                        d.fill(r, BTN);
                        if focus { d.fill([r[0], r[1], r[2], 1.0], ACCENT); }
                        if let Ok(runs) = &runs { self.preview(d, r, runs); }
                    }
                    COPY..ITEM => button(d, r, ["Copy JSON", "Copy custom", "Copy legacy"][i-COPY], mouse, focus, runs.is_ok()),
                    _ => button(d, r, ["Apply name", "Apply lore", "Clear name", "Clear lore"][i-ITEM], mouse, false, false),
                }
            }
            let _ = d.pop_clip();
        }
        scrollbar(d, [form[0],form[1],form[2] + 5.0,form[3]], self.scroll_y, layout.max_scroll);
        let status = match runs {
            Err(e) => e,
            Ok(_) if !self.status.is_empty() => &self.status,
            Ok(_) if self.focus == STOPS => "Arrows: select · Shift: move · Enter: edit · + / Delete",
            Ok(_) if self.focus == 2 => "{text} · {color} = RRGGBB · {hex} = #RRGGBB",
            Ok(_) => "Enter: activate / newline · Esc: close",
        };
        d.text(&fit(d, status, w - 16.0), [x + 8.0, y + h - 40.0], TEXT, false);
        button(d, layout.controls[BACK], "Back", mouse, self.focus == BACK, true);
    }
}

fn stop_index(x: f32, r: Rect, count: usize) -> usize {
    (((x - r[0]) * count as f32 / (r[2] + 2.0)) as usize).min(count - 1)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[derive(Default)]
    struct PreviewDraw {
        glyphs: Vec<mod_api::Text>,
        depth: usize,
    }

    impl mod_api::DrawContext for PreviewDraw {
        fn fill(&mut self, _: Rect, _: u32) {}
        fn text(&mut self, _: &str, _: [f32; 2], _: u32, _: bool) {}
        fn text_width(&self, text: &str) -> f32 { text.chars().count() as f32 * 6.0 }
        fn gui_paint(&mut self, draws: &[mod_api::GuiDraw]) -> Result<(), mod_api::TextFormError> {
            assert_eq!(self.depth, 2);
            for draw in draws {
                if let mod_api::GuiDraw::Text { text, .. } = draw { self.glyphs.push(text.clone()); }
            }
            Ok(())
        }
        fn push_clip(&mut self, _: Rect) -> Result<(), mod_api::GuiClipRefusal> { self.depth += 1; Ok(()) }
        fn pop_clip(&mut self) -> Result<(), mod_api::GuiClipRefusal> { self.depth -= 1; Ok(()) }
    }

    #[test]
    fn small_windows_reveal_focus_and_keep_item_actions_disabled() {
        for size in [[160., 180.], [320., 240.], [400., 300.], [800., 600.]] {
            let mut s = TextEditorScreen::new();
            let layout = Layout::new(size);
            let mut d = PreviewDraw::default();
            let form = layout.form;
            for _ in 0..ITEM {
                s.draw(&mut d, size, [-1.; 2], 0);
                let [x, y, w, h] = layout.rect(s.focus, s.scroll_y);
                assert!(y >= form[1] && y + h <= form[1] + form[3]);
                assert!(x >= form[0] && x + w <= form[0] + form[2] + 0.01);
                s.key("key.keyboard.tab", 0);
            }
            assert_eq!(s.focus, BACK);
            assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Back);
            s.scroll_at(-100., [form[0]+2., form[1]+2.], size);
            s.draw(&mut d, size, [-1.; 2], 0);
            assert_eq!(s.scroll_y, layout.max_scroll);
            let r = layout.rect(BACK - 1, s.scroll_y);
            assert_eq!(s.click([r[0]+2., r[1]+2.], size), ScreenAction::None);
            assert_eq!(s.status, UNAVAILABLE);
            assert!(!s.pending_paste && s.pending_clipboard.is_none());
            assert_eq!(d.depth, 0);
        }
    }

    #[test]
    fn preview_wraps_scrolls_then_yields_to_form_and_clamps_on_resize() {
        let size = [180., 200.];
        let mut s = TextEditorScreen::new();
        s.focus = PREVIEW;
        s.styles = [true; 5];
        s.text = format!("A{}\n😀", "b".repeat(200));
        let mut d = PreviewDraw::default();
        s.draw(&mut d, size, [-1.; 2], 0);
        assert_eq!(d.glyphs[0].plain(), "A");
        let style = &d.glyphs[0].style;
        assert_eq!(style.color.as_deref(), Some("#FF6699"));
        assert!([style.bold,style.italic,style.underlined,style.strikethrough,style.obfuscated].into_iter().all(|v| v == Some(true)));
        assert!(s.preview_max > 0.0);
        let form = s.scroll_y;
        let rect = Layout::new(size).rect(PREVIEW, form);
        let mouse = [rect[0]+5., rect[1]+5.];
        s.scroll_at(-100., mouse, size);
        assert_eq!(s.scroll_y, form);
        assert_eq!(s.preview_y, s.preview_max);
        d.glyphs.clear();
        s.draw(&mut d, size, mouse, 0);
        assert_eq!(d.glyphs.last().unwrap().plain(), "😀");
        assert_eq!(d.glyphs.last().unwrap().style.color.as_deref(), Some("#6699FF"));
        assert!(!d.glyphs.iter().any(|glyph| glyph.plain() == "A"));
        s.scroll_at(-1., mouse, size);
        assert!(s.scroll_y > form);
        s.key("key.keyboard.home", 0);
        assert_eq!(s.preview_y, 0.0);
        s.key("key.keyboard.end", 0);
        s.draw(&mut d, [800.,600.], mouse, 0);
        assert_eq!(s.preview_y, 0.0);
        assert_eq!(d.depth, 0);
    }

    #[test]
    fn keyboard_and_drag_timeline_reject_invalid_edits() {
        let mut s = TextEditorScreen::new();
        s.focus = STOPS;
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.left", 1);
        assert_eq!(s.colors, "#6699FF, #FF6699");
        s.ch('+');
        s.key("key.keyboard.delete", 0);
        s.key("key.keyboard.enter", 0);
        s.ch('F');
        assert_eq!(s.colors, "#6699FF, F");
        s.stop_action(0);
        assert_eq!(s.colors, "#6699FF, F");
        s.colors = "#000000, #888888, #FFFFFF".into();
        let size = [800.,600.];
        let r = Layout::new(size).controls[STOPS];
        s.click([r[0]+1.,r[1]+1.], size);
        s.drag([r[0]+r[2]-1.,r[1]+1.], size);
        s.release();
        assert_eq!(s.colors, "#888888, #FFFFFF, #000000");
        s.focus = STYLE;
        s.key("key.keyboard.space", 0);
        s.ch(' ');
        assert!(s.styles[0] && s.text.is_empty());
        s.focus = COPY;
        s.key("key.keyboard.enter", 0);
        assert!(s.pending_clipboard.is_some());
    }

    #[test]
    fn cut_waits_for_clipboard_and_word_motion_handles_unicode_space() {
        let mut s = TextEditorScreen::new();
        s.paste(Some("ab\u{2003}cd".into()));
        s.key("key.keyboard.left", 3);
        s.key("key.keyboard.x", 2);
        assert_eq!(s.pending_clipboard.take().as_deref(), Some("cd"));
        s.clipboard_result(false);
        assert_eq!(s.text, "ab\u{2003}cd");
        s.key("key.keyboard.x", 2);
        s.clipboard_result(true);
        assert_eq!(s.text, "ab\u{2003}");
    }

    #[test]
    fn cursor_selection_and_multiline_editing() {
        let mut s = TextEditorScreen::new();
        s.paste(Some("a😀\nbc".into()));
        s.key("key.keyboard.up", 0);
        s.key("key.keyboard.left", 1);
        s.ch('X');
        assert_eq!(s.text, "aX\nbc");
        s.key("key.keyboard.a", 2);
        s.key("key.keyboard.c", 2);
        assert_eq!(s.pending_clipboard.as_deref(), Some("aX\nbc"));
        s.key("key.keyboard.delete", 0);
        assert!(s.text.is_empty());
    }
    #[test]
    fn word_navigation_selection_and_deletion() {
        let mut s = TextEditorScreen::new();
        s.paste(Some("one  😀two\nthree".into()));
        s.key("key.keyboard.left", 2);
        s.key("key.keyboard.left", 3);
        s.key("key.keyboard.c", 2);
        assert_eq!(s.pending_clipboard.as_deref(), Some("😀two\n"));
        s.key("key.keyboard.backspace", 0);
        assert_eq!(s.text, "one  three");
        s.key("key.keyboard.backspace", 2);
        assert_eq!(s.text, "three");
        s.key("key.keyboard.delete", 2);
        assert!(s.text.is_empty());
    }
    #[test]
    fn modified_enter_does_not_export() {
        let mut s = TextEditorScreen::new();
        s.key("key.keyboard.enter", 3);
        assert!(s.pending_clipboard.is_none());
        assert_eq!(s.text, "\n");
    }
    #[test]
    fn formats_exports_and_validation() {
        let mut s = TextEditorScreen::new();
        s.text = "a\"😀".into(); s.mode = 1; s.styles[0] = true;
        s.export(0);
        let json: serde_json::Value = serde_json::from_str(s.pending_clipboard.take().unwrap().as_str()).unwrap();
        assert_eq!(json["bold"], true);
        assert_eq!(json["extra"][0]["color"], "#FF6699");
        assert_eq!(json["extra"][2]["color"], "#6699FF");
        s.export(2); assert!(s.pending_clipboard.take().unwrap().ends_with("§r"));
        s.colors = "invalid".into(); s.export(0); assert!(s.pending_clipboard.is_none());
    }
    #[test]
    fn default_gradient_and_paste_button_target_text() {
        let mut s = TextEditorScreen::new();
        s.text = "ab".into();
        assert_eq!(s.runs().unwrap(), vec![("a".into(), 0xff6699), ("b".into(), 0x6699ff)]);
        s.focus = 1;
        let r = Layout::new([800.0, 600.0]).controls[PASTE];
        s.click([r[0] + 1.0, r[1] + 1.0], [800.0, 600.0]);
        assert!(s.pending_paste);
        s.paste(Some("!".into()));
        assert_eq!(s.text, "!");
        assert_eq!(s.colors, "#FF6699, #6699FF");
        s.click([r[0] + 1.0, r[1] + 1.0], [800.0, 600.0]);
        s.paste(Some("x".repeat(32769)));
        assert_eq!(s.text, "!");
        s.key("key.keyboard.v", 2);
        s.paste(Some("?".into()));
        assert_eq!(s.text, "!?");
    }
    #[test]
    fn paste_targets_requested_field_after_focus_changes() {
        let mut s = TextEditorScreen::new();
        s.key("key.keyboard.v", 2);
        s.key("key.keyboard.tab", 0);
        s.paste(Some("hello".into()));
        assert_eq!(s.text, "hello");
        assert_eq!(s.focus, 1);
        s.key("key.keyboard.v", 2);
        s.paste(Some("bad\ncolor".into()));
        assert_eq!(s.colors, "#FF6699, #6699FF");
    }
    #[test]
    fn item_action_buttons_never_mutate_or_export() {
        let mut s = TextEditorScreen::new();
        s.text = "example".into();
        let size = [800.0, 600.0];
        for i in 0..4 {
            let r = Layout::new(size).controls[ITEM + i];
            assert_eq!(s.click([r[0] + 1.0, r[1] + 1.0], size), ScreenAction::None);
        }
        assert_eq!(s.text, "example");
        assert!(s.pending_clipboard.is_none());
    }
    #[test]
    fn stops_edit_and_preview_styles() {
        let mut s = TextEditorScreen::new();
        s.stop_action(2);
        assert_eq!(s.colors, "#FF6699, #B380CC, #6699FF");
        s.stop_action(0);
        assert_eq!(s.colors, "#B380CC, #FF6699, #6699FF");
        s.stop_action(3);
        assert_eq!(s.colors, "#FF6699, #6699FF");
        s.stop_action(3);
        assert_eq!(s.colors, "#FF6699, #6699FF");
    }
    #[test]
    fn paste_is_explicit_bounded_and_reports_failure() {
        let mut s = TextEditorScreen::new();
        s.key("key.keyboard.v", 2); assert!(s.pending_paste);
        s.paste(Some("hi\n😀".into())); assert_eq!(s.text, "hi\n😀");
        s.paste(Some("x".repeat(32768))); assert_eq!(s.text, "hi\n😀");
        s.clipboard_result(false); assert!(s.status.contains("unavailable"));
    }
}
