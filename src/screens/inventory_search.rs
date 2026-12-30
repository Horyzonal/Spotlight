//! Read-only inventory catalog. The app owns `SharedInventoryIndex`; closing this screen never
//! drops the index. app ScreenKind/ScreenInstance: add InventorySearch, id `inventory_search`.
//! Constructor: `InventorySearchScreen::new(state.inventory_index.clone(), initial_query)`.
//! Route key/ch/click/scroll/draw as other screens; call tick() after InventoryIndex::tick.
//! Input hooks: take pending_clipboard and call host.set_clipboard_text(&text) immediately;
//! report via clipboard_result. Take pending_clear, verify its epoch, then call clear_remembered
//! with host.config_files(), report via clear_result. Do not defer a clear across world changes.
//! pending_open: validate with InventoryIndex::resolve_open in client_tick_post, release State's
//! RefCell borrow before SDK screen transitions. Player => host.open_inventory(); Container =>
//! close only Spotlight's overlay (host.mod_screen_close), never the underlying native menu.
//! Inventory index and this screen never send container clicks, commands, gives or interactions.
//!
//! One cancellable search worker per screen; newest query replaces pending work. Only owned
//! item/source records cross threads. Stale generations never publish results or enable actions.

use super::{
    ACCENT, MUTED, ScreenAction, TEXT, button, button_row, draw_panel, error_line, fit, in_rect,
    panel_rect, screen_bg, title,
};
use crate::inventory_index::{
    self, IndexError, InventorySearchHit, InventorySource, OpenRequest, QUERY_LIMIT, SearchSort,
    SharedInventoryIndex,
};
use mod_api::DrawContext;
use std::sync::{
    Arc,
    atomic::{AtomicU64, Ordering},
    mpsc::{self, Receiver},
};
use std::thread::JoinHandle;

const VISIBLE_LIMIT: usize = 1024;
const BUTTONS: [&str; 7] = [
    "Duplicates",
    "Sort",
    "Clear…",
    "Open live",
    "Copy location",
    "Back",
    "History",
];
const GRID: usize = BUTTONS.len() + 1;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Confirm {
    Clear,
    Enable,
}
impl Confirm {
    fn lines(self) -> [&'static str; 3] {
        match self {
            Self::Clear => [
                "Clear this world/server across all dimensions?",
                "Items unchanged. Live search stays available.",
                "Keeps your recording preference.",
            ],
            Self::Enable => [
                "Save opened containers locally?",
                "This world/server only, all dimensions.",
                "Turning off retains history. Clear deletes it.",
            ],
        }
    }
}

pub fn has_token(query: &str, token: &str) -> bool {
    query
        .split_whitespace()
        .any(|word| word.eq_ignore_ascii_case(token))
}
pub fn toggle_token(query: &str, token: &str) -> String {
    if !has_token(query, token) {
        return format!(
            "{query}{}{token}",
            if query.is_empty() || query.ends_with(char::is_whitespace) {
                ""
            } else {
                " "
            }
        );
    }
    let mut out = String::new();
    let mut start = 0;
    for word in query.split_whitespace() {
        let offset = word.as_ptr() as usize - query.as_ptr() as usize;
        out.push_str(&query[start..offset]);
        if !word.eq_ignore_ascii_case(token) {
            out.push_str(word);
        }
        start = offset + word.len();
    }
    out.push_str(&query[start..]);
    out
}
pub fn freshness(live: bool, observed_at: i64, now: i64) -> String {
    if live {
        return "Live".into();
    }
    if observed_at <= 0 || observed_at > now {
        return "Unknown freshness (not live)".into();
    }
    let seconds = (now - observed_at) / 1000;
    let age = if seconds < 60 {
        format!("{seconds}s")
    } else if seconds < 3600 {
        format!("{}m", seconds / 60)
    } else if seconds < 86400 {
        format!("{}h", seconds / 3600)
    } else {
        format!("{}d", seconds / 86400)
    };
    format!("Stale · observed {age} ago")
}
pub fn source_location(source: &InventorySource) -> String {
    let position = source
        .position
        .map(|p| format!("{}, {}, {}", p[0], p[1], p[2]))
        .unwrap_or_else(|| "Unknown coordinates".into());
    format!(
        "{} · {position} · {}",
        source.name,
        if source.dimension.trim().is_empty() {
            "Unknown dimension"
        } else {
            &source.dimension
        }
    )
}

#[derive(Debug, Clone, Copy)]
pub struct GridLayout {
    pub columns: usize,
    pub cell_width: f32,
    pub card_height: f32,
}
impl GridLayout {
    pub fn new(width: f32) -> Self {
        let width = if width.is_finite() {
            width.max(1.0)
        } else {
            1.0
        };
        let columns = (width / 144.0).floor().clamp(1.0, 4.0) as usize;
        Self {
            columns,
            cell_width: width / columns as f32,
            card_height: 88.0,
        }
    }
    fn cell(self, index: usize, start_row: usize, rect: [f32; 4]) -> [f32; 4] {
        [
            rect[0] + (index % self.columns) as f32 * self.cell_width,
            rect[1] + (index / self.columns).saturating_sub(start_row) as f32 * 94.0,
            self.cell_width.min(rect[2]).max(1.0),
            self.card_height,
        ]
    }
    pub fn move_selection(self, selected: usize, count: usize, delta: isize) -> usize {
        selected
            .saturating_add_signed(delta)
            .min(count.saturating_sub(1))
    }
}

struct SearchJob {
    sources: Arc<[InventorySource]>,
    query: String,
    sort: SearchSort,
}
type SearchReply = (u64, Result<Vec<InventorySearchHit>, IndexError>);

pub struct InventorySearchScreen {
    index: SharedInventoryIndex,
    query: String,
    sort: SearchSort,
    origin: Option<(String, [f64; 3])>,
    revision: u64,
    epoch: u64,
    sources: Arc<[InventorySource]>,
    hits: Vec<InventorySearchHit>,
    selected_slot: Option<(String, u32, String, String)>,
    total: usize,
    selected: usize,
    start_row: usize,
    columns: usize,
    visible_rows: usize,
    /// Focus: search (0), toolbar (1..GRID), result grid (GRID).
    focus: usize,
    confirm: Option<Confirm>,
    notice: Option<String>,
    error: Option<String>,
    status: Option<String>,
    job: Option<SearchJob>,
    generation: Arc<AtomicU64>,
    reply: Option<Receiver<SearchReply>>,
    worker: Option<JoinHandle<()>>,
    searching: bool,
    pub pending_clipboard: Option<String>,
    pub pending_open: Option<OpenRequest>,
    pub pending_clear: Option<u64>,
}
impl InventorySearchScreen {
    pub fn new(index: SharedInventoryIndex, initial_query: &str) -> Self {
        let mut query = String::new();
        let mut units = 0;
        for c in initial_query
            .chars()
            .filter(|c| !c.is_control() || c.is_whitespace())
        {
            if units + c.len_utf16() > QUERY_LIMIT {
                break;
            }
            units += c.len_utf16();
            query.push(c);
        }
        let notice = (query != initial_query)
            .then(|| "Query limited to 32768 UTF-16 units; control characters removed".into());
        let mut screen = Self {
            index,
            query,
            sort: SearchSort::Relevance,
            origin: None,
            revision: u64::MAX,
            epoch: 0,
            sources: Arc::default(),
            hits: Vec::new(),
            selected_slot: None,
            total: 0,
            selected: 0,
            start_row: 0,
            columns: 1,
            visible_rows: 1,
            focus: 0,
            confirm: None,
            notice,
            error: None,
            status: None,
            job: None,
            generation: Arc::new(AtomicU64::new(0)),
            reply: None,
            worker: None,
            searching: false,
            pending_clipboard: None,
            pending_open: None,
            pending_clear: None,
        };
        screen.refresh();
        screen
    }
    /// Update from the same current world snapshot used by the app. Cross-dimension distances
    /// are never comparable; missing or nonfinite origins rank last.
    pub fn set_origin(&mut self, dimension: Option<&str>, position: Option<[f64; 3]>) {
        let next = dimension
            .zip(position.filter(|p| p.iter().all(|n| n.is_finite())))
            .map(|(d, p)| (d.into(), p));
        // Don't cancel a running job on every movement tick. The next idle frame
        // will pick up the latest position, including fractional block coordinates.
        if self.origin != next
            && !(self.sort == SearchSort::Distance && self.searching && self.job.is_none())
        {
            self.origin = next;
            if self.sort == SearchSort::Distance && !self.searching {
                self.restart();
            }
        }
    }
    fn refresh(&mut self) {
        let shared = self.index.clone();
        let index = shared.borrow();
        if index.revision() == self.revision {
            return;
        }
        let changed_scope = self.revision != u64::MAX && self.epoch != index.epoch();
        self.epoch = index.epoch();
        self.revision = index.revision();
        self.status = index.status().map(str::to_owned);
        if !changed_scope {
            self.remember_selection();
        }
        self.sources = index.sources().into();
        drop(index);
        if changed_scope {
            self.pending_open = None;
            self.pending_clipboard = None;
            self.pending_clear = None;
            self.confirm = None;
            self.selected_slot = None;
            self.origin = None;
            self.notice = None;
        }
        self.hits.clear();
        self.restart();
    }
    fn remember_selection(&mut self) {
        if let Some(hit) = self.hits.get(self.selected) {
            let source = &self.sources[hit.source];
            let item = &source.items[hit.item];
            self.selected_slot = Some((
                source.key.clone(),
                item.slot,
                item.id.clone(),
                item.variant.clone(),
            ));
        }
    }
    fn restart(&mut self) {
        self.remember_selection();
        self.pending_open = None;
        self.error = None;
        self.hits.clear();
        self.total = 0;
        self.selected = 0;
        self.start_row = 0;
        self.generation.fetch_add(1, Ordering::Relaxed);
        self.searching = true;
        self.job = Some(SearchJob {
            sources: self.sources.clone(),
            query: self.query.clone(),
            sort: self.sort,
        });
    }
    pub fn tick(&mut self) {
        self.refresh();
        if self.worker.as_ref().is_some_and(|w| w.is_finished()) {
            let joined = self.worker.take().unwrap().join();
            let reply = self.reply.take().and_then(|r| r.try_recv().ok());
            if let Some((generation, result)) = reply {
                if generation == self.generation.load(Ordering::Relaxed) {
                    self.finish(result);
                }
            } else if joined.is_err() && self.job.is_none() {
                self.finish(Err(IndexError::Invalid(
                    "Inventory search worker failed; edit query to retry".into(),
                )));
            }
        }
        if self.worker.is_some() {
            return;
        }
        let Some(job) = self.job.take() else {
            return;
        };
        if job.sources.is_empty() {
            self.finish(inventory_index::search(
                &job.query,
                &[],
                job.sort,
                None,
                || false,
            ));
            return;
        }
        let generation = self.generation.load(Ordering::Relaxed);
        let cancel = self.generation.clone();
        let origin = self.origin.clone();
        let (tx, rx) = mpsc::sync_channel(1);
        match std::thread::Builder::new()
            .name("spotlight-inventory-search".into())
            .spawn(move || {
                let result = inventory_index::search(
                    &job.query,
                    &job.sources,
                    job.sort,
                    origin.as_ref().map(|(d, p)| (d.as_str(), *p)),
                    || cancel.load(Ordering::Relaxed) != generation,
                );
                let _ = tx.send((generation, result));
            }) {
            Ok(worker) => {
                self.worker = Some(worker);
                self.reply = Some(rx);
            }
            Err(e) => self.finish(Err(IndexError::Invalid(format!(
                "Cannot start inventory search: {e}"
            )))),
        }
    }
    fn finish(&mut self, result: Result<Vec<InventorySearchHit>, IndexError>) {
        self.job = None;
        self.searching = false;
        match result {
            Ok(hits) => {
                self.total = hits.len();
                self.hits = hits.into_iter().take(VISIBLE_LIMIT).collect();
                if let Some((key, slot, id, variant)) = self.selected_slot.take() {
                    self.selected = self
                        .hits
                        .iter()
                        .position(|hit| {
                            let source = &self.sources[hit.source];
                            let item = &source.items[hit.item];
                            source.key == key
                                && item.slot == slot
                                && item.id == id
                                && item.variant == variant
                        })
                        .unwrap_or(0);
                    self.ensure_visible();
                }
                self.error = None;
            }
            Err(e) => {
                self.total = 0;
                self.hits.clear();
                self.error = Some(e.to_string());
            }
        }
    }
    fn selected(
        &self,
    ) -> Option<(
        &InventorySource,
        &crate::inventory_index::IndexedInventoryItem,
    )> {
        // Refuse actions even between an index update and this screen's next tick.
        let index = self.index.borrow();
        if self.searching || index.epoch() != self.epoch || index.revision() != self.revision {
            return None;
        }
        let hit = self.hits.get(self.selected)?;
        Some((
            &self.sources[hit.source],
            &self.sources[hit.source].items[hit.item],
        ))
    }
    fn activate(&mut self, action: usize) -> ScreenAction {
        match action {
            0 => {
                let next = toggle_token(&self.query, "is:duplicate");
                if next.encode_utf16().count() > QUERY_LIMIT {
                    self.error = Some("Query too long to add duplicate filter".into());
                } else {
                    self.query = next;
                    self.restart();
                }
            }
            1 => {
                self.sort = match self.sort {
                    SearchSort::Relevance => SearchSort::Name,
                    SearchSort::Name => SearchSort::Quantity,
                    SearchSort::Quantity => SearchSort::Recent,
                    SearchSort::Recent => SearchSort::Distance,
                    SearchSort::Distance => SearchSort::Relevance,
                };
                self.restart();
            }
            2 => {
                self.confirm = Some(Confirm::Clear);
                self.focus = 2;
            }
            3 => {
                if let Some((source, item)) = self.selected() {
                    if source.live {
                        self.pending_open = Some(OpenRequest {
                            epoch: self.epoch,
                            revision: self.revision,
                            source: source.key.clone(),
                            item: item.clone(),
                        });
                    } else {
                        self.notice =
                            Some("Remembered source is stale; open the container manually".into());
                    }
                }
            }
            4 => {
                if let Some((source, _)) = self.selected() {
                    self.pending_clipboard = Some(source_location(source));
                }
            }
            5 => return ScreenAction::Back,
            6 => {
                if self.index.borrow().history_enabled() {
                    self.history(false);
                } else {
                    self.confirm = Some(Confirm::Enable);
                    self.focus = 2;
                }
            }
            _ => {}
        }
        ScreenAction::None
    }
    fn history(&mut self, enabled: bool) {
        self.notice = None;
        if let Err(e) = self.index.borrow_mut().request_history(self.epoch, enabled) {
            self.error = Some(e.to_string());
        }
    }
    fn confirm_action(&mut self) {
        let action = self.confirm.take();
        self.focus = 0;
        if self.index.borrow().epoch() != self.epoch {
            return;
        }
        match action {
            Some(Confirm::Clear) => self.pending_clear = Some(self.epoch),
            Some(Confirm::Enable) => self.history(true),
            None => {}
        }
    }
    pub fn clipboard_result(&mut self, success: bool) {
        self.notice = Some(
            if success {
                "Location copied"
            } else {
                "Clipboard unavailable; not copied"
            }
            .into(),
        );
    }
    pub fn clear_result(&mut self, result: Result<(), IndexError>) {
        match result {
            Ok(()) => {
                self.refresh();
                self.notice = Some("Remembered inventories cleared; live items unchanged".into());
            }
            Err(e) => self.error = Some(e.to_string()),
        }
    }
    pub fn open_result(&mut self, result: Result<(), IndexError>) {
        if let Err(e) = result {
            self.error = Some(e.to_string());
        }
    }
    /// Text-only narration for the coordinator's accessibility facility.
    pub fn narration(&self, now: i64) -> String {
        if let Some(confirm) = self.confirm {
            return format!(
                "{} {} selected. Tab switches, Enter confirms.",
                confirm.lines().join(" "),
                if self.focus == 1 { "Confirm" } else { "Cancel" }
            );
        }
        let selected = self
            .selected()
            .map(|(s, it)| {
                format!(
                    "{}; {}; quantity {}; menu slot {}; {}; {}",
                    it.name,
                    it.id,
                    it.count,
                    it.slot,
                    source_location(s),
                    freshness(s.live, s.observed_at, now)
                )
            })
            .unwrap_or_default();
        format!(
            "Inventory search {}; {} results. History: {}. {selected}. {}",
            self.query,
            self.total,
            if self.index.borrow().history_enabled() {
                "On"
            } else {
                "Off"
            },
            self.error
                .as_deref()
                .or(self.notice.as_deref())
                .or(self.status.as_deref())
                .unwrap_or("")
        )
    }
    /// Coordinator supplies text from host.clipboard_text() inside the paste input hook.
    pub fn paste(&mut self, value: &str) {
        if self.confirm.is_some() || self.focus != 0 {
            return;
        }
        let mut units = self.query.encode_utf16().count();
        for c in value
            .chars()
            .filter(|c| !c.is_control() || c.is_whitespace())
        {
            if units + c.len_utf16() > QUERY_LIMIT {
                self.notice = Some("Pasted query limited to 32768 UTF-16 units".into());
                break;
            }
            units += c.len_utf16();
            self.query.push(if c.is_control() { ' ' } else { c });
        }
        self.restart();
    }
    pub fn ch(&mut self, c: char) {
        if self.confirm.is_some() || self.focus != 0 || c.is_control() {
            return;
        }
        if self.query.encode_utf16().count() + c.len_utf16() > QUERY_LIMIT {
            self.error = Some("Query limited to 32768 UTF-16 units".into());
            return;
        }
        self.query.push(c);
        self.restart();
    }
    fn ensure_visible(&mut self) {
        let row = self.selected / self.columns;
        if row < self.start_row {
            self.start_row = row;
        }
        if row >= self.start_row + self.visible_rows {
            self.start_row = row + 1 - self.visible_rows;
        }
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        if self.confirm.is_some() {
            match key {
                "key.keyboard.escape" => self.confirm = None,
                "key.keyboard.tab" | "key.keyboard.left" | "key.keyboard.right" => {
                    self.focus = if self.focus == 1 { 2 } else { 1 }
                }
                "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => {
                    if self.focus == 1 {
                        self.confirm_action();
                    } else {
                        self.confirm = None;
                    }
                }
                _ => {}
            }
            return ScreenAction::None;
        }
        let primary = modifiers & if cfg!(target_os = "macos") { 10 } else { 2 } != 0;
        match key {
            "key.keyboard.escape" => return ScreenAction::Back,
            "key.keyboard.tab" => {
                self.focus = if modifiers & 1 != 0 {
                    (self.focus + GRID) % (GRID + 1)
                } else {
                    (self.focus + 1) % (GRID + 1)
                }
            }
            "key.keyboard.f" if primary => self.focus = 0,
            "key.keyboard.backspace" if self.focus == 0 => {
                self.query.pop();
                self.restart();
            }
            "key.keyboard.up"
            | "key.keyboard.down"
            | "key.keyboard.left"
            | "key.keyboard.right"
            | "key.keyboard.page.up"
            | "key.keyboard.page.down" => {
                self.focus = GRID;
                let delta = match key {
                    "key.keyboard.up" => -(self.columns as isize),
                    "key.keyboard.down" => self.columns as isize,
                    "key.keyboard.left" => -1,
                    "key.keyboard.right" => 1,
                    "key.keyboard.page.up" => -((self.columns * self.visible_rows) as isize),
                    _ => (self.columns * self.visible_rows) as isize,
                };
                self.selected = GridLayout::new(self.columns as f32 * 144.0).move_selection(
                    self.selected,
                    self.hits.len(),
                    delta,
                );
                self.ensure_visible();
            }
            "key.keyboard.home" if self.focus == GRID => {
                self.selected = 0;
                self.ensure_visible();
            }
            "key.keyboard.end" if self.focus == GRID => {
                self.selected = self.hits.len().saturating_sub(1);
                self.ensure_visible();
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" => {
                return self.activate(if (1..GRID).contains(&self.focus) {
                    self.focus - 1
                } else {
                    3
                });
            }
            "key.keyboard.space" if (1..GRID).contains(&self.focus) => {
                return self.activate(self.focus - 1);
            }
            _ => {}
        }
        ScreenAction::None
    }
    pub fn scroll(&mut self, delta: f64) {
        if self.confirm.is_some() || !delta.is_finite() || delta == 0.0 {
            return;
        }
        self.focus = GRID;
        self.selected = self
            .selected
            .saturating_add_signed(if delta > 0.0 {
                -(self.columns as isize)
            } else {
                self.columns as isize
            })
            .min(self.hits.len().saturating_sub(1));
        self.ensure_visible();
    }
    fn toolbar_button(mut bar: [f32; 4], i: usize) -> [f32; 4] {
        if bar[2] >= 660.0 {
            return button_row(bar, BUTTONS.len(), i);
        }
        if i < 4 {
            return button_row(bar, 4, i);
        }
        bar[1] += 24.0;
        button_row(bar, 3, i - 4)
    }
    fn layout(size: [f32; 2]) -> ([f32; 4], [f32; 4], [f32; 4], [f32; 4]) {
        let p = panel_rect(size, 900.0, size[1]);
        let search = [p[0] + 8.0, p[1] + 28.0, (p[2] - 16.0).max(1.0), 22.0];
        let toolbar = [search[0], search[1] + 26.0, search[2], 22.0];
        let top = Self::toolbar_button(toolbar, BUTTONS.len() - 1)[1] + 38.0;
        let grid = [
            search[0],
            top,
            search[2],
            (p[1] + p[3] - top - 20.0).max(1.0),
        ];
        (p, search, toolbar, grid)
    }
    fn confirmation(p: [f32; 4]) -> ([f32; 4], [f32; 4]) {
        let r = [p[0] + 8.0, p[1] + 84.0, (p[2] - 16.0).max(1.0), 22.0];
        (button_row(r, 2, 0), button_row(r, 2, 1))
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let (p, search, toolbar, grid) = Self::layout(size);
        if self.confirm.is_some() {
            let (yes, no) = Self::confirmation(p);
            if in_rect(mouse, yes) {
                self.confirm_action();
            } else if in_rect(mouse, no) {
                self.confirm = None;
            }
            return ScreenAction::None;
        }
        if in_rect(mouse, search) {
            self.focus = 0;
            return ScreenAction::None;
        }
        for i in 0..BUTTONS.len() {
            if in_rect(mouse, Self::toolbar_button(toolbar, i)) {
                self.focus = i + 1;
                return self.activate(i);
            }
        }
        if in_rect(mouse, grid) {
            let layout = GridLayout::new(grid[2]);
            let column = ((mouse[0] - grid[0]) / layout.cell_width).floor() as usize;
            let local_y = mouse[1] - grid[1];
            let row = (local_y / 94.0).floor() as usize;
            let index = (row + self.start_row) * layout.columns + column;
            if local_y % 94.0 < layout.card_height && index < self.hits.len() {
                self.selected = index;
                self.focus = GRID;
            }
        }
        ScreenAction::None
    }
    pub fn draw(&mut self, d: &mut dyn DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let (p, search, toolbar, grid) = Self::layout(size);
        draw_panel(d, p);
        title(d, p, "Inventory search · visited containers");
        // The coordinator's host.millis() measures uptime, not Unix observation time.
        let now = crate::utilities::now_millis();
        if let Some(confirm) = self.confirm {
            for (i, line) in confirm.lines().iter().enumerate() {
                let message = fit(d, line, (p[2] - 16.0).max(1.0));
                d.text(
                    &message,
                    [p[0] + 8.0, p[1] + 32.0 + i as f32 * 15.0],
                    TEXT,
                    false,
                );
            }
            let (yes, no) = Self::confirmation(p);
            let label = if confirm == Confirm::Clear {
                "Clear remembered"
            } else {
                "Enable history"
            };
            button(d, yes, label, mouse, self.focus == 1, true);
            button(d, no, "Cancel", mouse, self.focus == 2, true);
            return;
        }
        button(
            d,
            search,
            if self.query.is_empty() {
                "Search name / ID · qty:>=16 · ench: · component:"
            } else {
                &self.query
            },
            mouse,
            self.focus == 0,
            true,
        );
        for (i, label) in BUTTONS.iter().enumerate() {
            let label = match i {
                0 if toolbar[2] < 400.0 => if has_token(&self.query, "is:duplicate") {
                    "Dupes: On"
                } else {
                    "Dupes: Off"
                }
                .into(),
                0 => format!(
                    "Duplicates: {}",
                    if has_token(&self.query, "is:duplicate") {
                        "On"
                    } else {
                        "Off"
                    }
                ),
                1 if toolbar[2] < 400.0 => format!("{:?}", self.sort),
                1 => format!("Sort: {:?}", self.sort),
                6 => if self.index.borrow().history_enabled() {
                    "History: On"
                } else {
                    "History: Off"
                }
                .into(),
                _ => (*label).into(),
            };
            let enabled = match i {
                3 => self.selected().is_some_and(|(s, _)| s.live),
                4 => self.selected().is_some(),
                _ => true,
            };
            button(
                d,
                Self::toolbar_button(toolbar, i),
                &label,
                mouse,
                self.focus == i + 1,
                enabled,
            );
        }
        let summary = if self.searching {
            "Searching…".into()
        } else {
            format!(
                "{} results · showing {} · snapshots may be stale · no items moved",
                self.total,
                self.hits.len()
            )
        };
        let summary = fit(d, &summary, grid[2]);
        d.text(&summary, [grid[0], grid[1] - 16.0], MUTED, false);
        let layout = GridLayout::new(grid[2]);
        self.columns = layout.columns;
        self.visible_rows = ((grid[3] + 6.0) / 94.0).floor().max(1.0) as usize;
        self.ensure_visible();
        if d.push_clip(grid).is_ok() {
            let start = self.start_row * layout.columns;
            let end = (start + (self.visible_rows + 1) * layout.columns).min(self.hits.len());
            for i in start..end {
                let hit = &self.hits[i];
                let source = &self.sources[hit.source];
                let it = &source.items[hit.item];
                let mut r = layout.cell(i, self.start_row, grid);
                r[2] = (r[2] - 4.0).max(1.0);
                draw_panel(d, r);
                if i == self.selected {
                    d.fill([r[0], r[1], 2.0, r[3]], ACCENT);
                }
                for (line, value) in [
                    format!("{} × {}", it.count, it.name),
                    format!("Slot {} · {}", it.slot, it.id),
                    source.name.clone(),
                    source
                        .position
                        .map(|[x, y, z]| format!("{x}, {y}, {z} · {}", source.dimension))
                        .unwrap_or_else(|| format!("Unknown coordinates · {}", source.dimension)),
                    freshness(source.live, source.observed_at, now),
                ]
                .iter()
                .enumerate()
                {
                    let value = fit(d, value, (r[2] - 12.0).max(1.0));
                    d.text(
                        &value,
                        [r[0] + 6.0, r[1] + 6.0 + line as f32 * 15.0],
                        if line == 0 { TEXT } else { MUTED },
                        false,
                    );
                }
            }
            if !self.searching && self.error.is_none() && self.hits.is_empty() {
                let message = fit(
                    d,
                    if self.query.is_empty() {
                        "No items indexed. Open a container to search it."
                    } else {
                        "No matching items."
                    },
                    grid[2],
                );
                d.text(&message, [grid[0], grid[1] + 8.0], MUTED, false);
            }
            let _ = d.pop_clip();
        }
        if let Some(error) = &self.error {
            error_line(d, size, error);
        } else if let Some(message) = self.status.as_deref().or(self.notice.as_deref()) {
            let message = fit(d, message, grid[2]);
            d.text(&message, [grid[0], p[1] + p[3] - 15.0], MUTED, false);
        }
    }
}

impl Drop for InventorySearchScreen {
    fn drop(&mut self) {
        self.generation.fetch_add(1, Ordering::Relaxed);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn inventory_ui_tokens_and_freshness_match_java() {
        assert_eq!(
            toggle_token("diamond  qty:>=16\t", "is:duplicate"),
            "diamond  qty:>=16\tis:duplicate"
        );
        assert_eq!(
            toggle_token("diamond  IS:DUPLICATE\tqty:>=16", "is:duplicate"),
            "diamond  \tqty:>=16"
        );
        assert_eq!(
            toggle_token("is:duplicate is:duplicate", "is:duplicate"),
            " "
        );
        assert!(!has_token(
            "name:is:duplicate is:duplicates",
            "is:duplicate"
        ));
        assert!(has_token("diamond\u{2003}is:duplicate", "is:duplicate"));
        for (observed, now, expected) in [
            (1000, 2000, "1s"),
            (1000, 61000, "1m"),
            (1000, 3601000, "1h"),
            (1000, 86401000, "1d"),
        ] {
            assert_eq!(
                freshness(false, observed, now),
                format!("Stale · observed {expected} ago")
            );
        }
        assert_eq!(freshness(true, 0, 0), "Live");
        assert!(freshness(false, 2000, 1000).starts_with("Unknown"));
    }
    #[test]
    fn inventory_ui_preserves_owner_bounds_queries_and_confirms_clear() {
        let index = inventory_index::InventoryIndex::shared();
        let mut screen = InventorySearchScreen::new(index.clone(), &"😀".repeat(QUERY_LIMIT));
        assert_eq!(screen.query.encode_utf16().count(), QUERY_LIMIT);
        screen.ch('a');
        assert_eq!(screen.query.encode_utf16().count(), QUERY_LIMIT);
        screen.key("key.keyboard.backspace", 0);
        assert_eq!(screen.query.encode_utf16().count(), QUERY_LIMIT - 2);
        screen.activate(2);
        assert!(screen.pending_clear.is_none());
        screen.key("key.keyboard.enter", 0);
        assert!(screen.pending_clear.is_none()); // Cancel is default.
        screen.activate(2);
        screen.key("key.keyboard.tab", 0);
        screen.key("key.keyboard.enter", 0);
        assert_eq!(screen.pending_clear, Some(index.borrow().epoch()));
        screen.pending_clear = None;
        index.borrow_mut().disconnect();
        screen.tick();
        assert!(screen.pending_clear.is_none());
        drop(screen);
        assert_eq!(std::rc::Rc::strong_count(&index), 1);
    }
    #[test]
    fn inventory_ui_worker_replaces_stale_query_and_draws_catalog() {
        let mut screen =
            InventorySearchScreen::new(inventory_index::InventoryIndex::shared(), "stone");
        screen.sources = Arc::from([InventorySource {
            key: "player".into(),
            name: "Player inventory".into(),
            dimension: "minecraft:overworld".into(),
            position: None,
            observed_at: 1,
            live: true,
            items: (0..20)
                .map(|slot| crate::inventory_index::IndexedInventoryItem {
                    slot,
                    id: "minecraft:stone".into(),
                    name: "Stone".into(),
                    count: 1,
                    damage: 0,
                    max_damage: 0,
                    enchantments: Vec::new(),
                    components: Vec::new(),
                    variant: "stone".into(),
                })
                .collect(),
        }]);
        screen.restart();
        screen.tick();
        screen.query = "diamond".into();
        screen.restart();
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(3);
        while screen.searching && std::time::Instant::now() < deadline {
            screen.tick();
            std::thread::sleep(std::time::Duration::from_millis(1));
        }
        assert!(!screen.searching);
        assert!(screen.hits.is_empty());
        screen.query = "stone".into();
        screen.restart();
        while screen.searching && std::time::Instant::now() < deadline {
            screen.tick();
            std::thread::sleep(std::time::Duration::from_millis(1));
        }
        assert_eq!(screen.total, 20);
        screen.selected = 8;
        screen.restart();
        let items = &mut Arc::make_mut(&mut screen.sources)[0].items;
        items.remove(0);
        items[7].count = 9;
        screen.finish(inventory_index::search(
            "stone",
            &screen.sources,
            SearchSort::Relevance,
            None,
            || false,
        ));
        assert_eq!(screen.selected, 7);
        screen.activate(3);
        let request = screen.pending_open.as_ref().unwrap();
        assert_eq!(request.source, "player");
        assert_eq!((request.item.slot, request.item.count), (8, 9));
        screen.activate(4);
        assert!(
            screen
                .pending_clipboard
                .as_ref()
                .unwrap()
                .contains("Unknown coordinates")
        );
        assert!(screen.narration(2).contains("Stone"));
        let mut draw = super::super::mock::MockDraw::default();
        screen.draw(&mut draw, [900.0, 600.0], [0.0, 0.0], 2);
        assert_eq!(draw.clip_depth, 0);
        assert!(draw.texts.iter().any(|(s, _, _)| s == "1 × Stone"));
        screen.activate(2);
        screen.draw(&mut draw, [900.0, 600.0], [0.0, 0.0], 2);
        assert!(
            draw.texts
                .iter()
                .any(|(s, _, _)| s.contains("Items unchanged"))
        );
        screen.confirm = None;
        screen.focus = 0;
        screen.query.clear();
        screen.paste("鑽石\n劍");
        assert_eq!(screen.query, "鑽石 劍");
    }
    #[test]
    fn inventory_ui_history_requires_confirmation_and_cancels_on_world_change() {
        let index = inventory_index::InventoryIndex::shared();
        let mut screen = InventorySearchScreen::new(index.clone(), "");
        let size = [320.0, 240.0];
        let (_, _, bar, grid) = InventorySearchScreen::layout(size);
        let history = InventorySearchScreen::toolbar_button(bar, 6);
        assert!(history[1] + history[3] < grid[1] && grid[3] >= 88.0);
        screen.click([history[0] + 1.0, history[1] + 1.0], size);
        assert!(
            screen
                .narration(1)
                .contains("Save opened containers locally?")
        );
        screen.key("key.keyboard.enter", 0);
        assert!(screen.confirm.is_none() && screen.error.is_none());
        screen.activate(6);
        screen.key("key.keyboard.tab", 0);
        index.borrow_mut().disconnect();
        screen.tick();
        assert!(screen.confirm.is_none());
        assert!(!index.borrow().history_enabled());
    }
    #[test]
    fn inventory_ui_empty_catalog_validates_filters_layout_is_bounded() {
        let mut screen =
            InventorySearchScreen::new(inventory_index::InventoryIndex::shared(), "qty:bad");
        screen.tick();
        assert!(screen.error.is_some());
        assert!(screen.hits.is_empty());
        for width in [1.0, 24.0, 144.0, 304.0, 480.0, 900.0] {
            let layout = GridLayout::new(width);
            assert!((1..=4).contains(&layout.columns));
            for index in 0..1024 {
                let cell = layout.cell(index, 0, [0.0, 0.0, width, 100.0]);
                assert!(cell[0] + cell[2] <= width + 0.001);
            }
            assert_eq!(layout.move_selection(0, 0, 1), 0);
            assert_eq!(layout.move_selection(0, 20, -1), 0);
            assert_eq!(layout.move_selection(19, 20, 1), 19);
        }
        assert_eq!(GridLayout::new(304.0).columns, 2);
        assert_eq!(GridLayout::new(900.0).columns, 4);
    }
}
