use std::io::Read;
use std::sync::mpsc::{self, Receiver};
use std::time::Duration;
use super::{button, in_rect, screen_bg, ScreenAction, ACCENT, BTN, MUTED, TEXT};

pub enum WikiClipboardIntent {
    Write(String),
    Paste,
}

pub struct WikiScreen {
    query: String,
    cursor: usize,
    anchor: Option<usize>,
    hit_positions: Vec<(usize, f32)>,
    hit_size: [f32; 2],
    pub pending_clipboard: Option<WikiClipboardIntent>,
    pending_cut: Option<(String, std::ops::Range<usize>)>,
    results: Vec<(String, String)>,
    cache: Vec<(String, Vec<(String, String)>)>,
    pending_query: Option<String>,
    pending: Option<Receiver<Result<Vec<(String, String)>, String>>>,
    status: String,
    page: usize,
    row_count: usize,
    pub pending_url: Option<String>,
}

fn encode(text: &str) -> String {
    let mut out = String::new();
    for b in text.bytes() {
        if b.is_ascii_alphanumeric() || b"-._~".contains(&b) { out.push(b as char); }
        else { out.push_str(&format!("%{b:02X}")); }
    }
    out
}

fn parse(bytes: &[u8]) -> Result<Vec<(String, String)>, String> {
    let value: serde_json::Value = serde_json::from_slice(bytes).map_err(|_| "Invalid wiki response")?;
    let root = value.as_array().filter(|a| a.len() == 4).ok_or("Invalid wiki response")?;
    let titles = root[1].as_array().ok_or("Invalid wiki titles")?;
    let urls = root[3].as_array().ok_or("Invalid wiki URLs")?;
    if titles.len() != urls.len() || titles.len() > 10 { return Err("Invalid wiki results".into()); }
    titles.iter().zip(urls).map(|(title, url)| {
        let title = title.as_str().filter(|s| !s.trim().is_empty() && s.chars().count() <= 512 && !s.chars().any(char::is_control)).ok_or("Invalid wiki title")?;
        url.as_str().ok_or("Invalid wiki URL")?;
        // Construct links from titles, never from untrusted response URLs.
        Ok((title.to_owned(), format!("https://minecraft.wiki/w/{}", encode(&title.replace(' ', "_")))))
    }).collect()
}

impl WikiScreen {
    pub fn new() -> Self { Self { query: String::new(), cursor: 0, anchor: None, hit_positions: Vec::new(), hit_size: [0.0; 2], pending_clipboard: None, pending_cut: None, results: Vec::new(), cache: Vec::new(), pending_query: None, pending: None, page: 0, row_count: 1, status: "Enter search terms, then Search".into(), pending_url: None } }
    fn search(&mut self) {
        let query = self.query.trim().to_owned();
        if query.is_empty() || query.chars().count() > 200 || query.chars().any(char::is_control) { self.status = "Enter 1–200 printable characters".into(); return; }
        self.pending = None;
        self.pending_query = None;
        self.page = 0;
        self.results.clear();
        if let Some(index) = self.cache.iter().position(|(key, _)| key == &query) {
            let entry = self.cache.remove(index);
            self.results = entry.1.clone();
            self.cache.push(entry);
            self.result_status();
            return;
        }
        self.status = "Searching minecraft.wiki…".into();
        self.pending_query = Some(query.clone());
        let (tx, rx) = mpsc::channel();
        self.pending = Some(rx);
        if let Err(e) = std::thread::Builder::new().name("spotlight-wiki".into()).spawn(move || {
            let result = (|| {
                let agent = ureq::AgentBuilder::new().timeout_connect(Duration::from_secs(3)).timeout(Duration::from_secs(5)).redirects(0).build();
                let response = agent.get("https://minecraft.wiki/api.php").query("action", "opensearch").query("format", "json").query("namespace", "0").query("limit", "10").query("search", &query).set("Accept", "application/json").set("User-Agent", "Spotlight/0.1 (Minecraft wiki search)").call().map_err(|e| format!("Search failed: {e}"))?;
                let mut bytes = Vec::new();
                response.into_reader().take(65537).read_to_end(&mut bytes).map_err(|e| format!("Search failed: {e}"))?;
                if bytes.len() > 65536 { return Err("Wiki response exceeds 64 KiB".into()); }
                parse(&bytes)
            })();
            let _ = tx.send(result);
        }) { self.pending = None; self.pending_query = None; self.status = format!("Search failed: {e}"); }
    }
    fn result_status(&mut self) {
        self.status = if self.results.is_empty() {
            "No suggestions; open browser search".into()
        } else {
            format!("{} results; select title to open wiki link", self.results.len())
        };
    }
    pub fn tick(&mut self) {
        if let Some(rx) = &self.pending {
            match rx.try_recv() {
                Ok(Ok(results)) => {
                    if let Some(query) = self.pending_query.take() {
                        if self.cache.len() == 32 { self.cache.remove(0); }
                        self.cache.push((query, results.clone()));
                    }
                    self.results = results;
                    self.result_status();
                    self.pending = None;
                }
                Ok(Err(e)) => { self.status = e; self.pending = None; self.pending_query = None; }
                Err(mpsc::TryRecvError::Disconnected) => { self.status = "Search worker stopped".into(); self.pending = None; self.pending_query = None; }
                Err(mpsc::TryRecvError::Empty) => {}
            }
        }
    }
    fn changed(&mut self) {
        self.hit_positions.clear();
        self.pending = None;
        self.pending_query = None;
        self.results.clear();
        self.page = 0;
        self.status = "Search terms changed; press Search".into();
    }
    fn layout(size: [f32; 2]) -> (f32, f32, usize) {
        let w = 580.0_f32.min((size[0] - 24.0).max(1.0));
        ((size[0] - w) / 2.0, w, (((size[1] - 190.0) / 24.0) as usize).clamp(1, 10))
    }
    fn selection(&self) -> std::ops::Range<usize> {
        let anchor = self.anchor.unwrap_or(self.cursor);
        anchor.min(self.cursor)..anchor.max(self.cursor)
    }
    fn delete_selection(&mut self) -> bool {
        let range = self.selection();
        self.anchor = None;
        if range.is_empty() { return false; }
        self.cursor = range.start;
        self.query.drain(range);
        true
    }
    pub fn clipboard_result(&mut self, success: bool) {
        if let Some((query, range)) = self.pending_cut.take() {
            if success && self.query == query {
                self.query.drain(range.clone());
                self.cursor = range.start;
                self.anchor = None;
                self.changed();
                self.status = "Cut to clipboard".into();
            } else if success {
                self.status = "Copied; search terms changed before cut".into();
            } else {
                self.status = "Clipboard unavailable; not cut".into();
            }
        } else {
            self.status = if success { "Copied to clipboard" } else { "Clipboard unavailable; not copied" }.into();
        }
    }
    pub fn paste(&mut self, value: Option<String>) {
        let Some(value) = value else { self.status = "Clipboard unavailable".into(); return; };
        let range = self.selection();
        let remaining = self.query.encode_utf16().count() - self.query[range].encode_utf16().count();
        if value.chars().any(char::is_control) || remaining + value.encode_utf16().count() > 200 {
            self.status = "Invalid or oversized clipboard".into();
            return;
        }
        if value.is_empty() { return; }
        self.delete_selection();
        self.query.insert_str(self.cursor, &value);
        self.cursor += value.len();
        self.changed();
        self.status = "Pasted clipboard".into();
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let shift = modifiers & 1 != 0;
        let primary = modifiers & if cfg!(target_os = "macos") { 8 } else { 2 } != 0;
        let selection = self.selection();
        if primary && modifiers & 4 == 0 && matches!(key, "key.keyboard.c" | "key.keyboard.x" | "key.keyboard.v") {
            if key == "key.keyboard.v" {
                self.pending_clipboard = Some(WikiClipboardIntent::Paste);
                self.pending_cut = None;
            } else if !selection.is_empty() {
                self.pending_clipboard = Some(WikiClipboardIntent::Write(self.query[selection.clone()].to_owned()));
                self.pending_cut = if key == "key.keyboard.x" { Some((self.query.clone(), selection)) } else { None };
            }
        } else if primary && key == "key.keyboard.a" {
            self.anchor = Some(0);
            self.cursor = self.query.len();
        } else if matches!(key, "key.keyboard.home" | "key.keyboard.end" | "key.keyboard.left" | "key.keyboard.right") {
            if shift { self.anchor.get_or_insert(self.cursor); } else { self.anchor = None; }
            self.cursor = match key {
                "key.keyboard.home" => 0,
                "key.keyboard.end" => self.query.len(),
                "key.keyboard.left" if !shift && !selection.is_empty() => selection.start,
                "key.keyboard.right" if !shift && !selection.is_empty() => selection.end,
                "key.keyboard.left" => self.query[..self.cursor].char_indices().last().map_or(0, |(i, _)| i),
                _ => self.cursor + self.query[self.cursor..].chars().next().map_or(0, char::len_utf8),
            };
        } else {
            match key {
                "key.keyboard.escape" => return ScreenAction::Back,
                "key.keyboard.enter" | "key.keyboard.keypad.enter" => self.search(),
                "key.keyboard.backspace" | "key.keyboard.delete" => {
                    let mut deleted = self.delete_selection();
                    if !deleted && key == "key.keyboard.backspace" && self.cursor > 0 {
                        let start = self.query[..self.cursor].char_indices().last().map_or(0, |(i, _)| i);
                        self.query.drain(start..self.cursor);
                        self.cursor = start;
                        deleted = true;
                    } else if !deleted && key == "key.keyboard.delete" && self.cursor < self.query.len() {
                        let end = self.cursor + self.query[self.cursor..].chars().next().unwrap().len_utf8();
                        self.query.drain(self.cursor..end);
                        deleted = true;
                    }
                    if deleted { self.changed(); }
                }
                _ => {}
            }
        }
        ScreenAction::None
    }
    pub fn ch(&mut self, c: char) {
        let range = self.selection();
        let remaining = self.query.encode_utf16().count() - self.query[range].encode_utf16().count();
        if !c.is_control() && remaining + c.len_utf16() <= 200 {
            self.delete_selection();
            self.query.insert(self.cursor, c);
            self.cursor += c.len_utf8();
            self.changed();
        }
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let (x, w, capacity) = Self::layout(size);
        self.row_count = capacity;
        if in_rect(mouse, [x,48.0,w,20.0]) && self.hit_size == size && !self.hit_positions.is_empty() {
            self.cursor = self.hit_positions.iter().min_by(|a, b| (a.1 - mouse[0]).abs().total_cmp(&(b.1 - mouse[0]).abs())).unwrap().0;
            self.anchor = None;
            return ScreenAction::None;
        }
        let third = w / 3.0;
        if in_rect(mouse, [x+third*2.0,size[1]-54.0,third,20.0]) { return ScreenAction::Back; }
        if in_rect(mouse, [x,74.0,(w/2.0-2.0).max(0.0),20.0]) { self.search(); }
        if self.pending.is_some() && in_rect(mouse, [x+w/2.0+2.0,74.0,(w/2.0-2.0).max(0.0),20.0]) {
            self.pending = None; self.pending_query = None; self.status = "Search cancelled".into();
        }
        if in_rect(mouse, [x,100.0,w,20.0]) {
            let query = self.query.trim();
            if query.is_empty() || query.chars().count() > 200 || query.chars().any(char::is_control) {
                self.status = "Enter 1–200 printable characters".into();
            } else {
                self.pending_url = Some(format!("https://minecraft.wiki/w/Special:Search?search={}", encode(query)));
                self.status = "Opening link confirmation…".into();
            }
        }
        self.page = self.page.min(self.results.len().saturating_sub(1)/capacity);
        if in_rect(mouse, [x,size[1]-54.0,(third-2.0).max(0.0),20.0]) { self.page = self.page.saturating_sub(1); }
        if in_rect(mouse, [x+third,size[1]-54.0,(third-2.0).max(0.0),20.0]) && (self.page+1)*capacity < self.results.len() { self.page += 1; }
        for (i, (_, url)) in self.results.iter().skip(self.page*capacity).take(capacity).enumerate() {
            if in_rect(mouse, [x,128.0+i as f32*24.0,w,20.0]) { self.pending_url = Some(url.clone()); self.status = "Opening link confirmation…".into(); break; }
        }
        ScreenAction::None
    }
    pub fn open_result(&mut self, ok: bool) { self.status = if ok { "Link confirmation opened" } else { "Link confirmation unavailable; try again" }.into(); }
    pub fn scroll(&mut self, delta: f64) {
        if delta > 0.0 { self.page = self.page.saturating_sub(1); }
        if delta < 0.0 && (self.page + 1) * self.row_count < self.results.len() { self.page += 1; }
    }
    fn tooltip(&self, size: [f32; 2], mouse: [f32; 2]) -> Option<&str> {
        if (size[1] - 74.0..=size[1] - 60.0).contains(&mouse[1]) { Some(&self.status) }
        else if (26.0..=40.0).contains(&mouse[1]) { Some("Only Search / Enter sends typed terms to https://minecraft.wiki/api.php. No keystroke requests, API key, inventory or coordinates. Links require confirmation.") }
        else { None }
    }
    pub fn draw(&mut self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0,0.0,size[0],size[1]], screen_bg());
        let (x, w, capacity) = Self::layout(size);
        self.row_count = capacity;
        d.text("Minecraft Wiki", [x,12.0], TEXT, false);
        d.text(&super::fit(d, "Search sends only typed terms to minecraft.wiki; no inventory or coordinates.", w), [x,28.0], MUTED, false);
        d.text(&super::fit(d, &self.status, w), [x,size[1]-72.0], TEXT, false);
        d.fill([x,48.0,w,20.0], ACCENT);
        d.fill([x+1.0,49.0,(w-2.0).max(0.0),18.0], BTN);
        let mut start = 0;
        while start < self.cursor && d.text_width(&self.query[start..self.cursor]) > (w-10.0).max(0.0) {
            start += self.query[start..].chars().next().unwrap().len_utf8();
        }
        let shown = super::fit(d, &self.query[start..], (w-10.0).max(0.0));
        self.hit_size = size;
        self.hit_positions.clear();
        self.hit_positions.push((start, x + 4.0));
        for (i, c) in shown.char_indices() {
            let end = i + c.len_utf8();
            self.hit_positions.push((start + end, x + 4.0 + d.text_width(&shown[..end])));
        }
        let selection = self.selection();
        let visible_start = selection.start.max(start).min(start + shown.len());
        let visible_end = selection.end.max(start).min(start + shown.len());
        if visible_start < visible_end {
            let left = x + 4.0 + d.text_width(&self.query[start..visible_start]);
            let right = x + 4.0 + d.text_width(&self.query[start..visible_end]);
            d.fill([left, 52.0, (right-left).max(0.0), 12.0], ACCENT);
        }
        d.text(&shown, [x+4.0,54.0], TEXT, false);
        if now_ms / 500 % 2 == 0 {
            let cx = x + 4.0 + d.text_width(&self.query[start..self.cursor]);
            d.fill([cx, 52.0, 1.0, 12.0], TEXT);
        }
        let half = w/2.0;
        button(d,[x,74.0,(half-2.0).max(0.0),20.0],"Search",mouse,false,true);
        button(d,[x+half+2.0,74.0,(half-2.0).max(0.0),20.0],"Cancel request",mouse,false,self.pending.is_some());
        button(d,[x,100.0,w,20.0],"Open browser search link",mouse,false,true);
        self.page = self.page.min(self.results.len().saturating_sub(1)/capacity);
        for (i,(title,_)) in self.results.iter().skip(self.page*capacity).take(capacity).enumerate() {
            button(d,[x,128.0+i as f32*24.0,w,20.0],title,mouse,false,true);
        }
        let third = w/3.0;
        button(d,[x,size[1]-54.0,(third-2.0).max(0.0),20.0],"Previous",mouse,false,self.page > 0);
        button(d,[x+third,size[1]-54.0,(third-2.0).max(0.0),20.0],"Next",mouse,false,(self.page+1)*capacity < self.results.len());
        button(d,[x+third*2.0,size[1]-54.0,third,20.0],"Back",mouse,false,true);
        if let Some(text) = self.tooltip(size, mouse) { let _ = d.gui_tooltip(&[mod_api::Text::literal(text)], mouse); }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn privacy_and_status_tooltips() {
        let mut screen = WikiScreen::new();
        let size = [800.0, 310.0];
        assert!(screen.tooltip(size, [0.0, 28.0]).unwrap().contains("No keystroke requests"));
        screen.status = "A long status".into();
        assert_eq!(screen.tooltip(size, [0.0, 238.0]), Some("A long status"));
        assert_eq!(screen.tooltip(size, [0.0, 100.0]), None);
    }
    #[test]
    fn cursor_edits_unicode_and_enforces_utf16_limit() {
        let mut screen = WikiScreen::new();
        for c in "a😀b".chars() { screen.ch(c); }
        screen.key("key.keyboard.left", 0);
        screen.key("key.keyboard.backspace", 0);
        screen.ch('雪');
        assert_eq!(screen.query, "a雪b");
        screen.key("key.keyboard.home", 0);
        screen.key("key.keyboard.delete", 0);
        assert_eq!(screen.query, "雪b");
        screen.key("key.keyboard.end", 0);
        for _ in 0..198 { screen.ch('x'); }
        screen.ch('😀');
        assert_eq!(screen.query.encode_utf16().count(), 200);
    }
    #[test]
    fn selection_replaces_unicode_and_mouse_uses_rendered_positions() {
        let mut screen = WikiScreen::new();
        for c in "a😀b".chars() { screen.ch(c); }
        screen.key("key.keyboard.left", 1);
        screen.key("key.keyboard.left", 1);
        screen.ch('雪');
        assert_eq!(screen.query, "a雪");
        let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
        screen.key("key.keyboard.a", primary);
        screen.ch('😀');
        assert_eq!(screen.query, "😀");
        screen.hit_size = [800.0, 310.0];
        screen.hit_positions = vec![(0, 114.0), (4, 124.0)];
        screen.click([116.0, 55.0], [800.0, 310.0]);
        assert_eq!(screen.cursor, 0);
        screen.click([123.0, 55.0], [800.0, 310.0]);
        assert_eq!(screen.cursor, 4);
        screen.key("key.keyboard.home", 1);
        screen.key("key.keyboard.delete", 0);
        assert_eq!(screen.query, "");
    }
    #[test]
    fn clipboard_selection_cut_failure_and_paste_limits() {
        let mut screen = WikiScreen::new();
        for c in "a😀b".chars() { screen.ch(c); }
        let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
        screen.key("key.keyboard.left", 1);
        screen.key("key.keyboard.left", 1);
        screen.key("key.keyboard.c", primary);
        assert!(matches!(screen.pending_clipboard.take(), Some(WikiClipboardIntent::Write(s)) if s == "😀b"));
        screen.clipboard_result(true);
        screen.key("key.keyboard.x", primary);
        assert!(matches!(screen.pending_clipboard.take(), Some(WikiClipboardIntent::Write(s)) if s == "😀b"));
        screen.clipboard_result(false);
        assert_eq!(screen.query, "a😀b");
        screen.key("key.keyboard.x", primary);
        screen.pending_clipboard.take();
        screen.clipboard_result(true);
        assert_eq!(screen.query, "a");
        screen.key("key.keyboard.v", primary);
        assert!(matches!(screen.pending_clipboard.take(), Some(WikiClipboardIntent::Paste)));
        screen.paste(Some("雪😀".into()));
        assert_eq!(screen.query, "a雪😀");
        screen.key("key.keyboard.a", primary);
        screen.paste(Some("x".repeat(200)));
        assert_eq!(screen.query.len(), 200);
        screen.paste(Some("x".repeat(201)));
        assert_eq!(screen.query.len(), 200);
        screen.paste(Some("\n".into()));
        screen.paste(None);
        assert_eq!(screen.query.len(), 200);
        screen.key("key.keyboard.a", primary);
        screen.key("key.keyboard.x", primary);
        screen.pending_clipboard.take();
        screen.ch('z');
        screen.clipboard_result(true);
        assert_eq!(screen.query, "z");
    }
    #[test]
    fn edits_discard_pending_results() {
        let mut screen = WikiScreen::new();
        let (tx, rx) = mpsc::channel();
        screen.pending = Some(rx);
        screen.results.push(("Old".into(), "old".into()));
        screen.page = 1;
        screen.ch('x');
        assert!(screen.pending.is_none());
        assert!(screen.results.is_empty());
        assert_eq!(screen.page, 0);
        assert!(tx.send(Ok(vec![])).is_err());
        assert_eq!(encode("diamond & 雪"), "diamond%20%26%20%E9%9B%AA");
    }
    #[test]
    fn layout_pagination_and_disabled_cancel() {
        let mut screen = WikiScreen::new();
        assert_eq!(WikiScreen::layout([800.0, 310.0]), (110.0, 580.0, 5));
        screen.results = (0..10).map(|i| (i.to_string(), i.to_string())).collect();
        screen.click([0.0, 0.0], [800.0, 310.0]);
        screen.scroll(-1.0);
        assert_eq!(screen.page, 1);
        screen.scroll(-1.0);
        assert_eq!(screen.page, 1);
        screen.scroll(1.0);
        assert_eq!(screen.page, 0);
        let status = screen.status.clone();
        screen.click([500.0, 80.0], [800.0, 310.0]);
        assert_eq!(screen.status, status);
        screen.click([120.0, 128.0], [800.0, 310.0]);
        assert_eq!(screen.pending_url.as_deref(), Some("0"));
    }
    #[test]
    fn completed_searches_are_cached_and_edits_cancel() {
        let mut screen = WikiScreen::new();
        screen.query = "stone".into();
        let (tx, rx) = mpsc::channel();
        screen.pending = Some(rx);
        screen.pending_query = Some("stone".into());
        tx.send(Ok(vec![("Stone".into(), "url".into())])).unwrap();
        screen.tick();
        assert_eq!(screen.cache.len(), 1);
        screen.search();
        assert!(screen.pending.is_none());
        assert_eq!(screen.results[0].0, "Stone");
        assert_eq!(screen.status, "1 results; select title to open wiki link");
        screen.ch('s');
        assert!(screen.pending_query.is_none());
        assert!(screen.results.is_empty());
    }
    #[test]
    fn search_link_requests_confirmation_and_reports_unavailability() {
        let mut screen = WikiScreen::new();
        screen.query = "diamond & 雪".into();
        screen.click([120.0, 105.0], [800.0, 310.0]);
        assert_eq!(screen.pending_url.take().as_deref(), Some("https://minecraft.wiki/w/Special:Search?search=diamond%20%26%20%E9%9B%AA"));
        screen.open_result(false);
        assert_eq!(screen.status, "Link confirmation unavailable; try again");
        screen.open_result(true);
        assert_eq!(screen.status, "Link confirmation opened");
        screen.query.clear();
        screen.click([120.0, 105.0], [800.0, 310.0]);
        assert!(screen.pending_url.is_none());
    }
    #[test]
    fn safe_links_and_invalid_responses() {
        let results = parse(br#"["x",["A/B #?"],[""],["javascript:alert(1)"]]"#).unwrap();
        assert_eq!(results[0].1, "https://minecraft.wiki/w/A%2FB_%23%3F");
        assert!(parse(br#"["x",["a"],[],[]]"#).is_err());
        assert!(parse(b"invalid").is_err());
    }
}
