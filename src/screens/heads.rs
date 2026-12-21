//! Head database screen — port of ui/HeadDatabaseScreen.kt (online grid).
//! Snapshot-driven like tasks.rs: the coordinator owns `heads::RemoteHeads`,
//! feeds cached heads via `new`/`sync`, drains `pending_refresh`
//! (`remote.refresh(cat, force)` + `remote.tick(files)` in client_tick_post),
//! and drains `pending_stacks` with `item_from_snbt` and `give_stack`.
//! Giving keeps the grid open. The coordinator must report errors with `give_result`.
//! Server mode: construct with `new_server`, refresh using `sync_server`, and drain
//! `pending_server_refresh` by collecting `heads::server_heads` on the client thread.
//! Never call remote refresh for server mode. Deliver queued stacks only into empty slots.


use std::sync::mpsc::{self, Receiver};
use std::time::{Duration, Instant};

use crate::fuzzy;
use crate::heads::{self, RemoteHead, CATEGORIES};

use super::{button, button_row, draw_panel, fit, in_rect, panel_rect, screen_bg, title, ScreenAction, ACCENT, BTN, BTN_HOT, MUTED, TEXT};

pub struct HeadsScreen {
    heads: Vec<RemoteHead>,
    server: Option<Vec<heads::ServerHead>>,
    pub pending_server_refresh: bool,
    previews: Vec<Option<mod_api::ItemStack>>,
    preview_attempted: Vec<bool>,
    status: String,
    /// Index into CATEGORIES; None = all cached categories.
    category: Option<usize>,
    query: String,
    cursor: usize,
    grid_focus: bool,
    filtered: Vec<usize>,
    search_revision: u64,
    search_due: Option<Instant>,
    search_job: Option<Receiver<(u64, Vec<usize>)>>,
    page: usize,
    /// Selected cell within the page.
    sel: usize,
    notice: String,
    /// Cached grid metrics from the last draw/click (key nav has no size).
    cols: usize,
    capacity: usize,
    scroll_over_grid: bool,
    /// Coordinator: `remote.refresh(cat, force)`, then `sync(remote.heads(cat),
    /// remote.status())` each tick until `remote.pending()` clears.
    pub pending_refresh: Option<(Option<String>, bool)>,
    /// Legacy coordinator field; intentionally never populated.
    pub pending_give: Vec<String>,
    /// Coordinator must parse these stacks and call `give_stack`, reporting its result.
    pub pending_stacks: Vec<String>,
}

impl HeadsScreen {
    pub fn new(heads: Vec<RemoteHead>, status: String) -> Self {
        let filtered = (0..heads.len()).collect();
        HeadsScreen {
            previews: vec![None; heads.len()],
            preview_attempted: vec![false; heads.len()],
            heads,
            server: None,
            pending_server_refresh: false,
            status,
            category: None,
            query: String::new(),
            cursor: 0,
            grid_focus: false,
            filtered,
            search_revision: 0,
            search_due: None,
            search_job: None,
            page: 0,
            sel: 0,
            notice: "Click head to give · Creative mode required".into(),
            cols: 1,
            capacity: 1,
            scroll_over_grid: false,
            pending_refresh: Some((None, false)),
            pending_give: Vec::new(),
            pending_stacks: Vec::new(),
        }
    }

    /// Open offline server browsing. The coordinator supplies a fresh client-thread snapshot.
    pub fn new_server(snapshot: Result<Vec<heads::ServerHead>, String>) -> Self {
        let mut screen = Self::new(Vec::new(), String::new());
        screen.pending_refresh = None;
        screen.server = Some(Vec::new());
        screen.sync_server(snapshot);
        screen
    }

    /// Replace the offline snapshot; errors clear stale entries, including after disconnect.
    pub fn sync_server(&mut self, snapshot: Result<Vec<heads::ServerHead>, String>) {
        if self.server.is_none() { return; }
        let (entries, status) = match snapshot {
            Ok(entries) => (entries, "Client-visible heads".to_string()),
            Err(error) => { self.pending_stacks.clear(); (Vec::new(), error) },
        };
        let mapped = entries.iter().map(|h| RemoteHead { id: h.id.clone(), name: h.name.clone(), texture: String::new(), tags: h.tags.iter().cloned().chain(std::iter::once(h.source.clone())).collect() }).collect();
        if self.server.as_ref() != Some(&entries) {
            self.server = Some(entries);
            self.heads = mapped;
            self.previews = vec![None; self.heads.len()];
            self.preview_attempted = vec![false; self.heads.len()];
            self.schedule_search(false);
        }
        self.status = status;
    }

    /// Coordinator feeds the current category cache + remote status.
    pub fn sync(&mut self, heads: Vec<RemoteHead>, status: String) {
        if self.server.is_some() { return; }
        self.status = status;
        if self.heads != heads {
            self.heads = heads;
            self.previews = vec![None; self.heads.len()];
            self.preview_attempted = vec![false; self.heads.len()];
            self.schedule_search(false);
        }
    }

    fn category_name(&self) -> Option<String> {
        self.category.map(|i| CATEGORIES[i].to_string())
    }

    fn schedule_search(&mut self, reset_page: bool) {
        self.search_revision = self.search_revision.wrapping_add(1);
        self.filtered.clear();
        if reset_page { self.page = 0; self.sel = 0; }
        if self.query.trim().is_empty() {
            self.filtered.extend(0..self.heads.len());
            self.search_due = None;
        } else {
            self.search_due = Some(Instant::now() + Duration::from_millis(200));
        }
        self.clamp();
    }

    fn rank(heads: &[RemoteHead], query: &str) -> Vec<usize> {
        let fields: Vec<_> = heads.iter().map(|h| [
            h.name.clone(),
            format!("minecraft-heads:{}", h.id),
            format!("Minecraft Heads {} minecraft:player_head", h.tags.join(" ")),
        ]).collect();
        let refs: Vec<Vec<&str>> = fields.iter().map(|f| f.iter().map(String::as_str).collect()).collect();
        let entries: Vec<_> = heads.iter().zip(&refs).map(|(h, f)| (h.id.as_str(), f.as_slice())).collect();
        fuzzy::rank_fields(query, &entries, &[], &[], usize::MAX)
            .into_iter().map(|(i, _)| i).collect()
    }

    fn pages(&self) -> usize {
        let cap = self.capacity.max(1);
        ((self.filtered.len() + cap - 1) / cap).max(1)
    }

    fn clamp(&mut self) {
        self.page = if self.capacity == 0 { 0 } else { self.page.min(self.pages() - 1) };
        let visible = self.visible();
        self.sel = self.sel.min(visible.saturating_sub(1));
    }

    fn visible(&self) -> usize {
        if self.capacity == 0 { return 0; }
        (self.filtered.len().saturating_sub(self.page * self.capacity)).min(self.capacity)
    }

    fn give_cell(&mut self, cell: usize) {
        let cap = self.capacity.max(1);
        let Some(&h) = self.filtered.get(self.page * cap + cell) else { return };
        let stack = self.server.as_ref().and_then(|entries| entries.get(h)).filter(|h| !h.stack.is_empty()).map(|h| h.stack.clone())
            .or_else(|| if self.server.is_none() { heads::stack_snbt(&self.heads[h]) } else { None });
        if let Some(stack) = stack {
            self.pending_stacks.push(stack);
            self.notice = "Creative copy queued".into();
        } else {
            self.notice = if self.server.is_some() { "Profile unavailable without network".into() } else { "Invalid head profile".into() };
        }
    }

    /// Report parsing, creative-mode, or inventory-full failures from the coordinator.
    pub fn give_result(&mut self, result: Result<(), String>) {
        self.notice = match result {
            Ok(()) => "Creative copy sent; server may reject".into(),
            Err(error) => format!("Give failed: {error}"),
        };
    }

    fn turn_page(&mut self, delta: i32) {
        if self.capacity == 0 { return; }
        let last = self.pages() - 1;
        self.page = (self.page as i32 + delta).clamp(0, last as i32) as usize;
        self.sel = 0;
    }

    pub fn key(&mut self, key: &str, _modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if self.grid_focus => {
                if self.visible() > 0 {
                    self.give_cell(self.sel);
                }
                ScreenAction::None
            }
            "key.keyboard.tab" => {
                self.grid_focus = !self.grid_focus;
                ScreenAction::None
            }
            "key.keyboard.home" if !self.grid_focus => {
                self.cursor = 0;
                ScreenAction::None
            }
            "key.keyboard.end" if !self.grid_focus => {
                self.cursor = self.query.len();
                ScreenAction::None
            }
            "key.keyboard.left" if !self.grid_focus => {
                self.cursor = self.query[..self.cursor].char_indices().last().map_or(0, |(i, _)| i);
                ScreenAction::None
            }
            "key.keyboard.right" if !self.grid_focus => {
                self.cursor += self.query[self.cursor..].chars().next().map_or(0, char::len_utf8);
                ScreenAction::None
            }
            "key.keyboard.left" => {
                self.sel = self.sel.saturating_sub(1);
                ScreenAction::None
            }
            "key.keyboard.right" => {
                self.sel = (self.sel + 1).min(self.visible().saturating_sub(1));
                ScreenAction::None
            }
            "key.keyboard.up" if self.grid_focus => {
                self.sel = self.sel.saturating_sub(self.cols);
                ScreenAction::None
            }
            "key.keyboard.down" if self.grid_focus => {
                self.sel = (self.sel + self.cols).min(self.visible().saturating_sub(1));
                ScreenAction::None
            }
            "key.keyboard.page.up" => {
                self.turn_page(-1);
                ScreenAction::None
            }
            "key.keyboard.page.down" => {
                self.turn_page(1);
                ScreenAction::None
            }
            "key.keyboard.backspace" | "key.keyboard.delete" if !self.grid_focus => {
                if key == "key.keyboard.backspace" {
                    let start = self.query[..self.cursor].char_indices().last().map_or(0, |(i, _)| i);
                    self.query.drain(start..self.cursor);
                    self.cursor = start;
                } else if let Some(c) = self.query[self.cursor..].chars().next() {
                    self.query.drain(self.cursor..self.cursor + c.len_utf8());
                }
                self.schedule_search(true);
                ScreenAction::None
            }
            "key.keyboard.space" if self.grid_focus => {
                if self.visible() > 0 { self.give_cell(self.sel); }
                ScreenAction::None
            }
            // Space types into the search (ch); not a give.
            "key.keyboard.space" => ScreenAction::None,
            _ => ScreenAction::None,
        }
    }

    pub fn ch(&mut self, c: char) {
        if !self.grid_focus && !c.is_control() && self.query.encode_utf16().count() + c.len_utf16() <= 256 {
            self.query.insert(self.cursor, c);
            self.cursor += c.len_utf8();
            self.schedule_search(true);
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let l = layout(size);
        self.cols = l.cols;
        self.capacity = l.capacity;
        self.clamp();
        if in_rect(mouse, l.search) {
            self.grid_focus = false;
            self.cursor = self.query.len();
            return ScreenAction::None;
        }
        if in_rect(mouse, l.refresh) {
            if self.server.is_some() { self.pending_server_refresh = true; }
            else { self.pending_refresh = Some((self.category_name(), true)); }
            return ScreenAction::None;
        }
        for (i, r) in l.cats.iter().enumerate() {
            if self.server.is_none() && in_rect(mouse, *r) {
                let category = if i == 0 { None } else { Some(i - 1) };
                if category == self.category {
                    self.page = 0;
                    self.sel = 0;
                    self.pending_refresh = Some((self.category_name(), false));
                    return ScreenAction::None;
                }
                self.category = category;
                self.page = 0;
                self.sel = 0;
                self.heads.clear();
                self.previews.clear();
                self.preview_attempted.clear();
                self.schedule_search(true);
                self.pending_refresh = Some((self.category_name(), false));
                return ScreenAction::None;
            }
        }
        for c in 0..4 {
            if in_rect(mouse, button_row(l.footer, 4, c)) {
                return match c {
                    0 => {
                        self.turn_page(-1);
                        ScreenAction::None
                    }
                    1 => {
                        self.turn_page(1);
                        ScreenAction::None
                    }
                    2 => ScreenAction::Open("skull"),
                    _ => ScreenAction::Back,
                };
            }
        }
        for cell in 0..self.visible().min(l.capacity) {
            if in_rect(mouse, cell_rect(&l, cell)) {
                self.sel = cell;
                self.grid_focus = true;
                self.give_cell(cell);
                return ScreenAction::None;
            }
        }
        ScreenAction::None
    }

    pub fn scroll_at(&mut self, delta: f64, mouse: [f32; 2], size: [f32; 2]) {
        let l = layout(size);
        self.cols = l.cols;
        self.capacity = l.capacity;
        self.scroll_over_grid = l.capacity > 0 && in_rect(mouse, [l.panel[0], l.grid_top, l.panel[2], (l.panel[1] + l.panel[3] - 64.0 - l.grid_top).max(0.0)]);
        self.clamp();
        self.scroll(delta);
    }

    /// Kotlin pages on wheel over the grid.
    pub fn scroll(&mut self, delta: f64) {
        if !self.scroll_over_grid || self.capacity == 0 { return; }
        if delta < 0.0 {
            self.turn_page(1);
        } else if delta > 0.0 {
            self.turn_page(-1);
        }
    }

    /// Poll one worker; stale results never apply to a newer query or cache.
    pub fn tick(&mut self) {
        if let Some(job) = &self.search_job {
            match job.try_recv() {
                Ok((revision, results)) => {
                    self.search_job = None;
                    if revision == self.search_revision {
                        self.filtered = results;
                        self.clamp();
                    }
                }
                Err(mpsc::TryRecvError::Disconnected) => {
                    self.search_job = None;
                    self.notice = "Head search failed; edit search to retry".into();
                }
                Err(mpsc::TryRecvError::Empty) => {}
            }
        }
        if self.search_job.is_none() && self.search_due.is_some_and(|due| Instant::now() >= due) {
            self.search_due = None;
            let heads = self.heads.clone();
            let query = self.query.clone();
            let revision = self.search_revision;
            let (tx, rx) = mpsc::channel();
            match std::thread::Builder::new().name("spotlight-head-search".into()).spawn(move || {
                let _ = tx.send((revision, Self::rank(&heads, &query)));
            }) {
                Ok(_) => self.search_job = Some(rx),
                Err(_) => self.notice = "Head search failed; edit search to retry".into(),
            }
        }
    }

    pub fn draw(&mut self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        self.draw_with_previews(d, size, mouse, now_ms, |_| None);
    }

    pub fn draw_with_previews(&mut self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64, mut parse: impl FnMut(&str) -> Option<mod_api::ItemStack>) {
        let l = layout(size);
        self.cols = l.cols;
        self.capacity = l.capacity;
        self.scroll_over_grid = l.capacity > 0 && in_rect(mouse, [l.panel[0], l.grid_top, l.panel[2], (l.panel[1] + l.panel[3] - 64.0 - l.grid_top).max(0.0)]);
        self.clamp();
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        draw_panel(d, l.panel);
        let cat = if self.server.is_some() { "Server heads".into() } else { self.category.map(|i| category_label(i + 1)).unwrap_or_else(|| "All heads".into()) };
        title(d, l.panel, &format!("Head database · {cat} · {} matches · Page {}", self.filtered.len(), self.page + 1));

        d.fill(l.search, BTN);
        if !self.grid_focus {
            d.fill([l.search[0], l.search[1], l.search[2], 1.0], ACCENT);
        }
        let shown = if self.query.is_empty() { "Search loaded head names and tags" } else { &self.query };
        let shown = fit(d, shown, l.search[2] - 10.0);
        d.text(&shown, [l.search[0] + 5.0, l.search[1] + 6.0], if self.query.is_empty() { MUTED } else { TEXT }, false);
        if !self.grid_focus && now_ms / 500 % 2 == 0 {
            let prefix = fit(d, &self.query[..self.cursor], l.search[2] - 10.0);
            let cx = l.search[0] + 5.0 + d.text_width(&prefix);
            d.fill([cx, l.search[1] + 4.0, 1.0, 12.0], TEXT);
        }

        button(d, l.refresh, if self.server.is_some() { "Refresh server" } else { "Refresh online" }, mouse, false, true);
        for (i, r) in l.cats.iter().enumerate().filter(|_| self.server.is_none()) {
            let selected = match self.category {
                None => i == 0,
                Some(c) => i == c + 1,
            };
            button(d, *r, &category_label(i), mouse, selected, true);
        }

        // Draw measures the real panel (key nav uses the cached metrics).
        let cap = l.capacity.max(1);
        let pages = ((self.filtered.len() + cap - 1) / cap).max(1);
        let page = self.page.min(pages - 1);
        let visible = self.visible();
        let mut preview_budget = 8;
        for cell in 0..visible {
            let r = cell_rect(&l, cell);
            let hot = in_rect(mouse, r) || (self.grid_focus && cell == self.sel);
            d.fill(r, if hot { BTN_HOT } else { BTN });
            if self.grid_focus && cell == self.sel {
                d.fill([r[0], r[1], 2.0, r[3]], ACCENT);
            }
            if let Some(&h) = self.filtered.get(page * cap + cell) {
                if !self.preview_attempted[h] && preview_budget > 0 {
                    self.preview_attempted[h] = true;
                    preview_budget -= 1;
                    if let Some(server) = &self.server {
                        self.previews[h] = parse(&server[h].stack);
                    } else {
                        let command = heads::give_command(&self.heads[h]);
                        if let Some(profile) = command.split_once("minecraft:profile=").and_then(|(_, rest)| rest.split_once(",minecraft:custom_name=").map(|(p, _)| p)) {
                            self.previews[h] = parse(&format!("{{id:\"minecraft:player_head\",count:1,components:{{\"minecraft:profile\":{profile}}}}}"));
                        }
                    }
                }
                if let Some(stack) = &self.previews[h] {
                    d.item_stack(stack, [r[0] + (r[2] - 32.0) / 2.0, r[1] + 4.0], 32.0);
                }
                let name = fit(d, &self.heads[h].name, r[2] - 6.0);
                d.text(&name, [r[0] + 3.0, r[1] + 39.0], TEXT, false);
            }
        }

        for (c, label) in ["Previous", "Next", "Player skull", "Back"].iter().enumerate() {
            button(d, button_row(l.footer, 4, c), label, mouse, false, true);
        }
        let hovered = (0..visible).find(|&cell| in_rect(mouse, cell_rect(&l, cell)))
            .and_then(|cell| self.filtered.get(page * cap + cell))
            .map(|&i| if let Some(server) = &self.server { format!("{} · {} · {}", server[i].name, server[i].source, server[i].tags.join(", ")) } else { format!("{} · Minecraft Heads · {}", self.heads[i].name, self.heads[i].tags.join(", ")) });
        let searching = self.search_due.is_some() || self.search_job.is_some();
        let status = fit(d, if searching { "Searching loaded heads…" } else { hovered.as_deref().unwrap_or(&self.status) }, l.panel[2] - 16.0);
        d.text(&status, [l.panel[0] + 8.0, l.panel[1] + l.panel[3] - 29.0], MUTED, false);
        let notice = fit(d, &self.notice, l.panel[2] - 16.0);
        d.text(&notice, [l.panel[0] + 8.0, l.panel[1] + l.panel[3] - 15.0], super::error_color(), false);
    }
}

/// "All heads" + the 10 provider categories, '-' → ' ', first char uppercased.
fn category_label(i: usize) -> String {
    if i == 0 {
        return "All heads".into();
    }
    let raw = CATEGORIES[i - 1].replace('-', " ");
    let mut c = raw.chars();
    match c.next() {
        Some(f) => f.to_uppercase().collect::<String>() + c.as_str(),
        None => raw,
    }
}

struct Layout {
    panel: [f32; 4],
    search: [f32; 4],
    refresh: [f32; 4],
    cats: Vec<[f32; 4]>,
    grid_top: f32,
    cols: usize,
    cell_w: f32,
    capacity: usize,
    footer: [f32; 4],
}

/// Kotlin init metrics: panel ≤1000, category columns ≤6, grid columns pw/64,
/// 56px cell step, footer + status reserve 64px.
fn layout(size: [f32; 2]) -> Layout {
    let panel = panel_rect(size, 1000.0, size[1] - 16.0);
    let [px, py, pw, ph] = panel;
    let search = [px + 8.0, py + 26.0, pw - 16.0, 20.0];
    let refresh = [px + 8.0, py + 50.0, pw - 16.0, 20.0];
    let cat_cols = 6.min(((pw / 110.0).max(1.0)) as usize);
    let n = CATEGORIES.len() + 1;
    let cw = (pw - 16.0) / cat_cols as f32;
    let cats = (0..n)
        .map(|i| {
            [
                px + 8.0 + (i % cat_cols) as f32 * cw,
                py + 74.0 + (i / cat_cols) as f32 * 22.0,
                cw - 2.0,
                20.0,
            ]
        })
        .collect();
    let cat_rows = (n + cat_cols - 1) / cat_cols;
    let grid_top = py + 80.0 + cat_rows as f32 * 22.0;
    let cols = (((pw - 8.0) / 64.0).max(1.0)) as usize;
    let cell_w = (pw - 8.0) / cols as f32 - 2.0;
    let rows = (((py + ph - 64.0) - grid_top) / 56.0).max(0.0) as usize;
    let capacity = cols * rows;
    let footer = [px + 8.0, py + ph - 54.0, pw - 16.0, 20.0];
    Layout { panel, search, refresh, cats, grid_top, cols, cell_w, capacity, footer }
}

fn cell_rect(l: &Layout, cell: usize) -> [f32; 4] {
    let x = l.panel[0] + 4.0 + (cell % l.cols) as f32 * (l.cell_w + 2.0);
    let y = l.grid_top + (cell / l.cols) as f32 * 56.0;
    [x, y, l.cell_w, 54.0]
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn head(n: usize) -> RemoteHead {
        RemoteHead {
            id: format!("8667ba71-b85a-4004-af54-457a9734ee{n:02x}"),
            name: format!("Head {n}"),
            texture: format!("dGV4dHVyZQ{n}"),
            tags: vec!["taggy".into()],
        }
    }

    fn screen(n: usize) -> HeadsScreen {
        let mut s = HeadsScreen::new((0..n).map(head).collect(), "cached".into());
        // Measure the grid like a draw would (key nav needs cached metrics).
        let l = layout(SIZE);
        s.cols = l.cols;
        s.capacity = l.capacity.max(1);
        s
    }

    fn finish_search(s: &mut HeadsScreen) {
        if s.search_due.is_some() { s.search_due = Some(Instant::now()); }
        let deadline = Instant::now() + Duration::from_secs(5);
        while s.search_due.is_some() || s.search_job.is_some() {
            assert!(Instant::now() < deadline, "search timed out");
            s.tick();
            std::thread::yield_now();
        }
    }

    #[test]
    fn enter_gives_selected_and_stays_open() {
        let mut s = screen(3);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert!(s.pending_give.is_empty());
        s.key("key.keyboard.tab", 0);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert_eq!(s.pending_stacks.len(), 1);
        assert!(s.pending_stacks[0].contains("minecraft:profile"));
        // Batch: another give queues, grid stays open.
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.pending_stacks.len(), 2);
        assert_ne!(s.pending_stacks[0], s.pending_stacks[1]);
    }

    #[test]
    fn debounce_and_stale_worker_results() {
        let mut s = screen(3);
        s.ch('1');
        s.tick();
        assert!(s.search_job.is_none());
        assert!(s.filtered.is_empty());
        s.search_due = Some(Instant::now());
        s.tick();
        assert!(s.search_job.is_some());
        s.key("key.keyboard.backspace", 0);
        s.ch('2');
        finish_search(&mut s);
        assert_eq!(s.filtered, vec![2]);
        s.ch('x');
        s.sync(vec![head(9)], "updated".into());
        s.key("key.keyboard.backspace", 0);
        s.key("key.keyboard.backspace", 0);
        assert_eq!(s.filtered, vec![0]);
    }

    #[test]
    fn search_filters_and_backspace_restores() {
        let mut s = screen(3);
        for c in "Head 2".chars() {
            s.ch(c);
        }
        finish_search(&mut s);
        assert_eq!(s.filtered.len(), 1);
        assert_eq!(s.heads[s.filtered[0]].name, "Head 2");
        for _ in 0..6 {
            s.key("key.keyboard.backspace", 0);
        }
        assert_eq!(s.filtered.len(), 3);
    }

    #[test]
    fn search_ranks_separate_fields_and_shows_hover_details() {
        let mut s = HeadsScreen::new(vec![
            RemoteHead { name: "Red".into(), tags: vec!["stone".into()], ..head(0) },
            RemoteHead { name: "Red stone".into(), tags: vec![], ..head(1) },
        ], "cached".into());
        for c in "red stone".chars() { s.ch(c); }
        finish_search(&mut s);
        assert_eq!(s.filtered, vec![0, 1]);
        let r = cell_rect(&layout(SIZE), 0);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [r[0] + 1.0, r[1] + 1.0], 0);
        assert!(d.texts.iter().any(|(text, _, _)| text == "Red · Minecraft Heads · stone"));
    }

    #[test]
    fn click_cell_gives_and_footer_routes() {
        let mut s = screen(3);
        let l = layout(SIZE);
        let r = cell_rect(&l, 1);
        assert_eq!(s.click([r[0] + 5.0, r[1] + 5.0], SIZE), ScreenAction::None);
        assert_eq!(s.pending_stacks.len(), 1);
        assert_eq!(s.sel, 1);
        let skull = button_row(l.footer, 4, 2);
        assert_eq!(s.click([skull[0] + 5.0, skull[1] + 5.0], SIZE), ScreenAction::Open("skull"));
        let back = button_row(l.footer, 4, 3);
        assert_eq!(s.click([back[0] + 5.0, back[1] + 5.0], SIZE), ScreenAction::Back);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
    }

    #[test]
    fn category_and_refresh_queue_requests() {
        let mut s = screen(3);
        let l = layout(SIZE);
        // Category 1 = "alphabet" (index 1 in the button row).
        let r = l.cats[1];
        assert_eq!(s.click([r[0] + 5.0, r[1] + 5.0], SIZE), ScreenAction::None);
        assert_eq!(s.pending_refresh, Some((Some("alphabet".into()), false)));
        assert_eq!(s.category, Some(0));
        let rf = l.refresh;
        s.click([rf[0] + 5.0, rf[1] + 5.0], SIZE);
        assert_eq!(s.pending_refresh, Some((Some("alphabet".into()), true)));
        // "All heads" resets to None.
        let all = l.cats[0];
        s.click([all[0] + 5.0, all[1] + 5.0], SIZE);
        assert_eq!(s.pending_refresh, Some((None, false)));
    }

    #[test]
    fn sync_clamps_page_and_selection() {
        let mut s = screen(200);
        let l = layout(SIZE);
        s.draw(&mut MockDraw::default(), SIZE, [l.panel[0], l.grid_top], 0);
        s.scroll(-1.0); // page 2
        s.scroll(-1.0);
        assert!(s.page > 0);
        s.sync(vec![head(0)], "updated".into());
        assert_eq!(s.page, 0);
        assert_eq!(s.sel, 0);
        assert_eq!(s.status, "updated");
        assert_eq!(s.filtered.len(), 1);
    }

    #[test]
    fn server_snapshot_refresh_and_disconnect() {
        let head = heads::ServerHead { id: "visible:0".into(), name: "Test".into(), source: "Inventory".into(), tags: vec!["head".into()], stack: "{id:test}".into() };
        let mut screen = HeadsScreen::new_server(Ok(vec![head]));
        assert!(screen.pending_refresh.is_none());
        screen.give_cell(0);
        assert_eq!(screen.pending_stacks, ["{id:test}"]);
        screen.sync_server(Err("Join a world first".into()));
        assert!(screen.pending_stacks.is_empty());
        assert!(screen.heads.is_empty());
        assert_eq!(screen.status, "Join a world first");
    }

    #[test]
    fn empty_grid_enter_is_noop() {
        let mut s = screen(0);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert!(s.pending_give.is_empty());
    }

    #[test]
    fn category_switch_hides_old_heads_and_utf16_limit_is_exact() {
        let mut s = screen(3);
        let r = layout(SIZE).cats[1];
        s.click([r[0] + 5.0, r[1] + 5.0], SIZE);
        s.key("key.keyboard.enter", 0);
        assert!(s.pending_give.is_empty());
        s.sync(vec![head(4)], "cached".into());
        assert_eq!(s.filtered.len(), 1);
        s.query = "x".repeat(255);
        s.cursor = s.query.len();
        s.ch('😀');
        assert_eq!(s.query.len(), 255);
    }

    #[test]
    fn zero_row_grid_does_not_draw_or_click_heads() {
        let mut s = screen(1);
        let size = [800.0, 180.0];
        let l = layout(size);
        assert_eq!(l.capacity, 0);
        let mut d = MockDraw::default();
        s.draw(&mut d, size, [-100.0, -100.0], 0);
        assert!(!d.texts.iter().any(|(t, _, _)| t == "Head 0"));
        s.key("key.keyboard.enter", 0);
        assert!(s.pending_give.is_empty());
        let r = cell_rect(&l, 0);
        s.click([r[0] + 1.0, r[1] + 1.0], size);
        assert!(s.pending_give.is_empty());
    }

    #[test]
    fn scrolling_respects_grid_bounds_and_page_limits() {
        let mut s = screen(200);
        let mut d = MockDraw::default();
        let l = layout(SIZE);
        let bottom = l.panel[1] + l.panel[3] - 64.0;
        for mouse in [[l.panel[0] - 1.0, l.grid_top], [l.panel[0] + l.panel[2], l.grid_top],
            [l.panel[0], l.grid_top - 1.0], [l.panel[0], bottom]] {
            s.draw(&mut d, SIZE, mouse, 0);
            s.scroll(-1.0);
            assert_eq!(s.page, 0);
        }
        s.draw(&mut d, SIZE, [l.panel[0], l.grid_top], 0);
        s.scroll(0.0);
        s.scroll(1.0);
        assert_eq!(s.page, 0);
        for _ in 0..200 { s.scroll(-1.0); }
        assert_eq!(s.page, s.pages() - 1);
        s.scroll(1.0);
        assert_eq!(s.page, s.pages() - 2);
        s.draw(&mut d, [800.0, 180.0], [400.0, 150.0], 0);
        s.scroll(-1.0);
        s.key("key.keyboard.page.down", 0);
        assert_eq!(s.page, 0);
    }

    #[test]
    fn scroll_uses_current_event_position_without_draw() {
        let mut s = screen(200);
        let l = layout(SIZE);
        s.scroll_at(-1.0, [l.panel[0], l.grid_top], SIZE);
        assert_eq!(s.page, 1);
        s.scroll_at(-1.0, [l.panel[0] - 1.0, l.grid_top], SIZE);
        assert_eq!(s.page, 1);
    }

    #[test]
    fn opening_refreshes_and_resize_updates_keyboard_paging() {
        let mut s = screen(200);
        assert_eq!(s.pending_refresh, Some((None, false)));
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-1.0, -1.0], 0);
        let first_capacity = s.capacity;
        s.key("key.keyboard.page.down", 0);
        assert_eq!(s.page, 1);
        let resized = [400.0, 350.0];
        s.draw(&mut d, resized, [-1.0, -1.0], 0);
        assert_ne!(s.capacity, first_capacity);
        assert_eq!(s.capacity, layout(resized).capacity);
        s.key("key.keyboard.tab", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.pending_stacks[0], heads::stack_snbt(&s.heads[s.filtered[s.page * s.capacity]]).unwrap());
    }

    #[test]
    fn search_cursor_and_grid_focus() {
        let mut s = screen(3);
        for c in "H😀ad".chars() { s.ch(c); }
        s.key("key.keyboard.home", 0);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.delete", 0);
        s.ch('e');
        assert_eq!(s.query, "Head");
        finish_search(&mut s);
        s.key("key.keyboard.tab", 0);
        s.ch('x');
        assert_eq!(s.query, "Head");
        s.key("key.keyboard.space", 0);
        assert_eq!(s.pending_stacks.len(), 1);
    }

    #[test]
    fn search_resets_selection_and_reselecting_category_keeps_cache() {
        let mut s = screen(3);
        s.key("key.keyboard.tab", 0);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.tab", 0);
        s.ch('H');
        finish_search(&mut s);
        assert_eq!(s.sel, 0);
        let all = layout(SIZE).cats[0];
        s.click([all[0] + 1.0, all[1] + 1.0], SIZE);
        assert_eq!(s.filtered.len(), 3);
        assert_eq!(s.pending_refresh, Some((None, false)));
    }

    #[test]
    fn reselecting_category_resets_page_and_keeps_results() {
        let mut s = screen(200);
        s.turn_page(1);
        assert_eq!(s.page, 1);
        s.sel = 2;
        let all = layout(SIZE).cats[0];
        s.click([all[0] + 1.0, all[1] + 1.0], SIZE);
        assert_eq!((s.page, s.sel, s.filtered.len()), (0, 0, 200));
        assert_eq!(s.pending_refresh, Some((None, false)));
    }

    #[test]
    fn search_hint_only_shows_when_empty() {
        let mut s = screen(1);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-1.0, -1.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Search loaded head names and tags"));
        s.ch('H');
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-1.0, -1.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "H"));
        assert!(!d.texts.iter().any(|(t, _, _)| t == "Search loaded head names and tags"));
    }

    #[test]
    fn preview_uses_each_visible_head_profile() {
        let mut s = screen(2);
        let mut d = MockDraw::default();
        let mut inputs = Vec::new();
        s.draw_with_previews(&mut d, SIZE, [-100.0, -100.0], 0, |snbt| {
            inputs.push(snbt.to_owned());
            None
        });
        assert_eq!(inputs.len(), 2);
        assert!(inputs[0].contains("id:\"minecraft:player_head\""));
        assert!(inputs[0].contains(&head(0).texture));
        assert!(inputs[1].contains(&head(1).texture));
        assert!(inputs[0].contains("\"minecraft:profile\""));
    }

    #[test]
    fn previews_are_bounded_and_failures_are_not_retried() {
        let mut s = screen(20);
        let mut d = MockDraw::default();
        let mut attempts = 0;
        for _ in 0..3 {
            s.draw_with_previews(&mut d, SIZE, [-1.0, -1.0], 0, |_| {
                attempts += 1;
                None
            });
        }
        assert_eq!(attempts, 20);
        s.sync(vec![head(0)], "updated".into());
        s.draw_with_previews(&mut d, SIZE, [-1.0, -1.0], 0, |_| {
            attempts += 1;
            None
        });
        assert_eq!(attempts, 21);
    }

    #[test]
    fn draw_smoke() {
        let mut s = screen(2);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        let texts: Vec<&str> = d.texts.iter().map(|(t, _, _)| t.as_str()).collect();
        assert!(texts.iter().any(|t| t.contains("Head database")));
        assert!(texts.contains(&"Head 0"));
        assert!(texts.contains(&"Refresh online"));
        assert!(texts.contains(&"Player skull"));
        assert_eq!(d.clip_depth, 0);
    }
}
