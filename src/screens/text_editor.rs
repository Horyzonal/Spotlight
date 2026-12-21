//! Text editor. Clipboard access is performed by the coordinator during input hooks.
use super::{button, draw_panel, fit, in_rect, panel_rect, screen_bg, ScreenAction, MUTED, TEXT};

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
}

impl TextEditorScreen {
    pub fn new() -> Self {
        Self { text: String::new(), colors: "#FF6699, #6699FF".into(), custom: "<#{color}>{text}".into(), mode: 1, selected_stop: 0, styles: [false; 5], focus: 0, status: String::new(), pending_clipboard: None, pending_paste: false, replace_paste: false, paste_focus: 0, cursors: [(0, 0), ("#FF6699, #6699FF".len(), "#FF6699, #6699FF".len()), ("<#{color}>{text}".len(), "<#{color}>{text}".len())] }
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
        if stops.is_empty() || stops.len() > 16 { return; }
        let i = self.selected_stop.min(stops.len() - 1);
        match action {
            0 if i > 0 => { stops.swap(i, i - 1); self.selected_stop = i - 1; }
            1 if i + 1 < stops.len() => { stops.swap(i, i + 1); self.selected_stop = i + 1; }
            2 if stops.len() < 16 => {
                let parse = |s: &str| u32::from_str_radix(s.strip_prefix('#').unwrap_or(s), 16).ok().filter(|_| s.trim_start_matches('#').len() == 6);
                let (Some(a), Some(b)) = (parse(&stops[i]), parse(&stops[(i + 1).min(stops.len() - 1)])) else { return; };
                let color = [16, 8, 0].iter().fold(0, |v, shift| v | (((((a >> shift) & 255) + ((b >> shift) & 255) + 1) / 2) << shift));
                stops.insert(i + 1, format!("#{color:06X}")); self.selected_stop = i + 1;
            }
            3 if stops.len() > if self.mode == 1 { 2 } else { 1 } => { stops.remove(i); self.selected_stop = i.min(stops.len() - 1); }
            _ => return,
        }
        self.colors = stops.join(", ");
        self.cursors[1] = (self.colors.len(), self.colors.len());
    }

    fn preview(&self, d: &mut dyn mod_api::DrawContext, rect: [f32; 4]) {
        let Ok(runs) = self.runs() else { return; };
        let mut x = rect[0];
        let mut y = rect[1];
        let mut draws = Vec::new();
        for (text, color) in runs {
            for c in text.chars() {
                if c == '\n' { x = rect[0]; y += 10.0; continue; }
                let mut glyph = mod_api::Text::literal(c.to_string());
                glyph.style.color = Some(format!("#{color:06X}"));
                glyph.style.bold = Some(self.styles[0]); glyph.style.italic = Some(self.styles[1]);
                glyph.style.underlined = Some(self.styles[2]); glyph.style.strikethrough = Some(self.styles[3]);
                glyph.style.obfuscated = Some(self.styles[4]);
                let width = d.text_width(&c.to_string()) + if self.styles[0] { 1.0 } else { 0.0 };
                if x > rect[0] && x + width > rect[0] + rect[2] { x = rect[0]; y += 10.0; }
                if y + 9.0 > rect[1] + rect[3] { break; }
                draws.push(mod_api::GuiDraw::Text { text: glyph, x: x as i32, y: y as i32, color: 0xffffffff, shadow: false });
                x += width;
            }
            if y + 9.0 > rect[1] + rect[3] { break; }
        }
        let _ = d.gui_paint(&draws);
    }

    fn runs(&self) -> Result<Vec<(String, u32)>, &'static str> {
        if self.text.contains('\0') || self.text.chars().count() > 4096 || self.text.encode_utf16().count() > 8192 { return Err("Text exceeds limits or contains NUL"); }
        let tokens: Vec<_> = self.colors.split(|c: char| c == ',' || c.is_whitespace()).filter(|s| !s.is_empty()).collect();
        if tokens.is_empty() || tokens.len() > 16 { return Err("Expected 1–16 RGB colors"); }
        let colors: Vec<u32> = tokens.iter().map(|s| s.strip_prefix('#').unwrap_or(s)).map(|s| {
            if s.len() == 6 && s.bytes().all(|b| b.is_ascii_hexdigit()) { u32::from_str_radix(s, 16).ok() } else { None }
        }).collect::<Option<_>>().ok_or("Expected six-digit RGB colors")?;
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
        self.pending_clipboard = Some(value);
    }

    pub fn clipboard_result(&mut self, success: bool) { self.status = if success { "Copied to clipboard" } else { "Clipboard unavailable; not copied" }.into(); }
    fn word_boundary(field: &str, cursor: usize, backwards: bool) -> usize {
        if backwards {
            let prefix = &field[..cursor];
            let end = prefix.trim_end_matches(char::is_whitespace).len();
            prefix[..end].rfind(char::is_whitespace).map_or(0, |i| i + 1)
        } else {
            let suffix = &field[cursor..];
            let end = suffix.find(char::is_whitespace).unwrap_or(suffix.len());
            cursor + end + (suffix[end..].len() - suffix[end..].trim_start_matches(char::is_whitespace).len())
        }
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => return ScreenAction::Back,
            "key.keyboard.tab" => self.focus = (self.focus + if modifiers & 1 != 0 { 2 } else { 1 }) % 3,
            "key.keyboard.v" if modifiers & (2 | 8) != 0 => { self.paste_focus = self.focus; self.replace_paste = false; self.pending_paste = true; },
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if modifiers & (2 | 8) != 0 && modifiers & (1 | 4) == 0 => self.export(0),
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if self.focus == 0 => self.ch('\n'),
            "key.keyboard.a" if modifiers & (2 | 8) != 0 => { let len = self.field().len(); self.cursors[self.focus] = (len, 0); },
            "key.keyboard.c" | "key.keyboard.x" if modifiers & (2 | 8) != 0 => {
                let (a, b) = self.selection();
                if a != b { self.pending_clipboard = Some(self.field()[a..b].to_owned()); if key.ends_with(".x") { self.insert(""); } }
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
        if c == '\0' || (c.is_control() && !(c == '\n' && self.focus == 0)) { return; }
        self.insert(c.encode_utf8(&mut [0; 4]));
    }
    fn rect(size: [f32; 2], row: usize, col: usize, count: usize) -> [f32; 4] {
        let [x, y, w, _] = panel_rect(size, 620.0, 440.0);
        let cell = (w - 24.0) / count as f32;
        [x + 12.0 + col as f32 * cell, y + 34.0 + row as f32 * 26.0, cell - 4.0, 20.0]
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        for row in 0..3 { if in_rect(mouse, Self::rect(size, row, 0, 1)) { self.focus = row; return ScreenAction::None; } }
        if in_rect(mouse, Self::rect(size, 3, 0, 2)) { self.mode = (self.mode + 1) % 4; }
        if in_rect(mouse, Self::rect(size, 3, 1, 2)) { self.focus = 0; self.paste_focus = 0; self.replace_paste = true; self.pending_paste = true; }
        for i in 0..5 { if in_rect(mouse, Self::rect(size, 4, i, 5)) { self.styles[i] = !self.styles[i]; } }
        for i in 0..3 { if in_rect(mouse, Self::rect(size, 5, i, 3)) { self.export(i); } }
        let count = self.stop_tokens().len().min(16);
        for i in 0..count {
            if in_rect(mouse, Self::rect(size, 7, i, count)) {
                self.selected_stop = i;
                let token = self.stop_tokens()[i];
                let start = token.as_ptr() as usize - self.colors.as_ptr() as usize;
                self.cursors[1] = (start + token.len(), start);
                self.focus = 1;
                return ScreenAction::None;
            }
        }
        for i in 0..4 { if in_rect(mouse, Self::rect(size, 8, i, 4)) { self.stop_action(i); } }
        if in_rect(mouse, Self::rect(size, 13, 0, 1)) { return ScreenAction::Back; }
        ScreenAction::None
    }
    pub fn scroll(&mut self, _: f64) {}
    pub fn tick(&mut self) {}
    pub fn draw(&mut self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let p = panel_rect(size, 620.0, 440.0);
        draw_panel(d, p);
        d.text("Text editor · Tab: field · Enter: newline · Ctrl/Cmd+Enter: copy JSON", [p[0] + 12.0, p[1] + 12.0], TEXT, false);
        for (i, (name, value)) in [("Text", &self.text), ("Colors", &self.colors), ("Custom", &self.custom)].iter().enumerate() {
            let label = format!("{name}: {}", value.replace('\n', " ↵ "));
            button(d, Self::rect(size, i, 0, 1), &label, mouse, self.focus == i, true);
        }
        button(d, Self::rect(size, 3, 0, 2), &["Mode: SOLID", "Mode: GRADIENT", "Mode: RAINBOW", "Mode: INTERLEAVED"][self.mode], mouse, false, true);
        button(d, Self::rect(size, 3, 1, 2), "Paste input", mouse, false, true);
        for (i, name) in ["Bold", "Italic", "Underline", "Strike", "Obfuscated"].iter().enumerate() { button(d, Self::rect(size, 4, i, 5), &format!("{name}: {}", if self.styles[i] { "ON" } else { "OFF" }), mouse, false, true); }
        for (i, name) in ["Copy JSON", "Copy custom", "Copy legacy"].iter().enumerate() { button(d, Self::rect(size, 5, i, 3), name, mouse, false, true); }
        for (i, name) in ["Apply name", "Apply lore", "Clear name", "Clear lore"].iter().enumerate() { button(d, Self::rect(size, 6, i, 4), name, mouse, false, false); }
        let stops = self.stop_tokens();
        for (i, stop) in stops.iter().take(16).enumerate() {
            let r = Self::rect(size, 7, i, stops.len().min(16));
            let color = u32::from_str_radix(stop.strip_prefix('#').unwrap_or(stop), 16).unwrap_or(0x555555);
            d.fill(r, 0xff000000 | (color & 0xffffff));
            if i == self.selected_stop.min(stops.len() - 1) { d.text("*", [r[0] + 2.0, r[1] + 2.0], TEXT, true); }
        }
        for (i, name) in ["Move left", "Move right", "Add stop", "Remove stop"].iter().enumerate() {
            button(d, Self::rect(size, 8, i, 4), name, mouse, false, true);
        }
        d.text("Select stop to edit its hex value in Colors", [p[0] + 12.0, p[1] + 274.0], MUTED, false);
        d.text("Live preview", [p[0] + 12.0, p[1] + 292.0], MUTED, false);
        self.preview(d, [p[0] + 12.0, p[1] + 306.0, (p[2] - 24.0).max(0.0), 30.0]);
        let status = match self.runs() { Ok(_) => &self.status, Err(e) => e };
        let status = fit(d, status, (p[2] - 24.0).max(0.0));
        d.text(&status, [p[0] + 12.0, p[1] + 340.0], TEXT, false);
        d.text("Item edits unavailable: no safe held-slot replacement API", [p[0] + 12.0, p[1] + 356.0], MUTED, false);
        button(d, Self::rect(size, 13, 0, 1), "Back", mouse, false, true);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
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
        let r = TextEditorScreen::rect([800.0, 600.0], 3, 1, 2);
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
            let r = TextEditorScreen::rect(size, 6, i, 4);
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
