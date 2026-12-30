//! Locations screen — ports ui/AddLocationScreen.kt + LocationEditScreen.kt +
//! the palette's location menu (SpotlightScreen.kt:672) and the delete confirm
//! pattern (ConfirmSpotlightScreen.kt: Cancel focused, Ctrl+Enter confirms).
//! List, source picker, editor and delete confirmation.
//!
//! Prefill comes from the coordinator's world snapshot: player feet + dimension
//! and the targeted block (not Kotlin's 256-block ray). The coordinator intercepts Ctrl+V
//! inside the key hook, reads `clipboard_text()` (input-event-only API) and
//! calls `paste(text)`.
//!
//! Persistence is storage::Locations over the static ConfigFiles handle.
//! Fail-closed: a failed load refuses saves (the original file stays intact);
//! a failed save rolls the in-memory records back. Look picks queue
//! `pending_look` like look.rs; teleport is server-authoritative `/tp @s`.

use mod_api::ConfigFiles;

use crate::storage::{self, Locations, SavedLocation};
use crate::world;

use super::{button, draw_panel, error_line, fit, in_rect, screen_bg, title, ScreenAction, ACCENT, BTN, MUTED, TEXT};

const LABELS: [&str; 5] = ["Name", "X", "Y", "Z", "Dimension"];

enum Mode {
    List,
    Add(usize),
    Actions(usize),
    Edit { values: [String; 5], field: usize, cursors: [usize; 5], anchors: [Option<usize>; 5], id: Option<String> },
    Confirm { index: usize, sel: usize },
}

pub struct LocationsScreen {
    files: &'static dyn ConfigFiles,
    scope: String,
    locations: Locations,
    /// Sorted snapshot of `locations.list(scope)` the rows index into.
    listed: Vec<SavedLocation>,
    load_ok: bool,
    pos: Option<[f64; 3]>,
    eye_height: Option<f32>,
    yaw: Option<f32>,
    dimension: Option<String>,
    target_block: Option<[i32; 3]>,
    build_height: Option<(i32, i32)>,
    mode: Mode,
    query: String,
    selected: usize,
    error: Option<String>,
    edit_hits: std::cell::RefCell<([f32; 2], [Vec<(usize, f32)>; 5])>,
    edit_drag: Option<usize>,
    /// Coordinator: `entity_set_rotation` in client_tick_post (see look.rs).
    pub pending_look: Option<[f32; 2]>,
}

impl LocationsScreen {
    pub fn new(files: &'static dyn ConfigFiles, scope: String, snap: &world::Snapshot) -> Self {
        let (locations, load_ok, error) = match Locations::load(files) {
            Ok(l) => (l, true, None),
            Err(e) => (Locations::default(), false, Some(format!("Cannot load locations: {e}"))),
        };
        let mut s = LocationsScreen {
            files,
            scope,
            locations,
            listed: Vec::new(),
            load_ok,
            pos: snap.position.filter(|_| snap.in_world),
            eye_height: snap.eye_height.filter(|_| snap.in_world),
            yaw: snap.yaw_pitch.filter(|_| snap.in_world).map(|(y, _)| y),
            dimension: snap.dimension.clone().filter(|_| snap.in_world),
            target_block: snap.target_block.as_ref().filter(|_| snap.in_world).map(|(p, _)| *p),
            build_height: snap.build_height.filter(|_| snap.in_world),
            mode: Mode::List,
            query: String::new(),
            selected: 0,
            error,
            edit_hits: std::cell::RefCell::new(([0., 0.], std::array::from_fn(|_| Vec::new()))),
            edit_drag: None,
            pending_look: None,
        };
        s.rebuild();
        s
    }

    /// Refresh before input and before draining rotation. Never carry edits or writes
    /// into a different world/dimension; scope is supplied by the coordinator.
    pub fn refresh(&mut self, scope: &str, snap: &world::Snapshot) {
        let dimension = snap.dimension.clone().filter(|_| snap.in_world);
        if self.scope != scope || self.dimension != dimension || !snap.in_world {
            self.pending_look = None;
            self.mode = Mode::List;
            self.release();
            self.error = None;
        }
        if self.scope != scope {
            self.scope = scope.into();
            self.query.clear();
            self.selected = 0;
            self.rebuild();
        }
        self.pos = snap.position.filter(|_| snap.in_world);
        self.eye_height = snap.eye_height.filter(|_| snap.in_world);
        self.yaw = snap.yaw_pitch.filter(|_| snap.in_world).map(|(y, _)| y);
        self.dimension = dimension;
        self.target_block = snap.target_block.as_ref().filter(|_| snap.in_world).map(|(p, _)| *p);
        self.build_height = snap.build_height.filter(|_| snap.in_world);
    }

    fn rebuild(&mut self) {
        self.listed = self.locations.list(&self.scope).map(|v| v.into_iter().cloned().collect()).unwrap_or_default();
        if !self.query.is_empty() {
            let labels: Vec<_> = self.listed.iter().map(|l| format!("{} {} {} {} {}", l.name, l.x, l.y, l.z, l.dimension)).collect();
            let refs: Vec<_> = labels.iter().map(String::as_str).collect();
            self.listed = crate::fuzzy::rank(&self.query, &refs).into_iter().map(|(i, _)| self.listed[i].clone()).collect();
        }
        self.selected = self.selected.min(self.listed.len().saturating_sub(1));
    }

    fn actions(&mut self) -> ScreenAction {
        self.mode = Mode::Actions(0);
        ScreenAction::None
    }

    fn run_action(&mut self, action: usize) -> ScreenAction {
        self.mode = Mode::List;
        match action {
            0 => self.teleport(self.selected),
            1 => self.edit(self.selected),
            2 => self.look_at(self.selected),
            _ => self.delete_selected(),
        }
    }

    fn delete_selected(&mut self) -> ScreenAction {
        if !self.listed.is_empty() {
            self.mode = Mode::Confirm { index: self.selected, sel: 0 };
        }
        ScreenAction::None
    }

    fn choose(&mut self, i: usize) -> ScreenAction {
        match i {
            0 if self.target_block.is_none() => self.add_current(),
            0 | 1 => self.add_looked_at(),
            2 => self.add_current(),
            3 => {
                self.error = Some("Press Ctrl+V to paste clipboard coordinates".into());
                ScreenAction::None
            }
            _ => {
                self.cancel_edit();
                ScreenAction::None
            }
        }
    }

    fn world_prefill(&self) -> Result<([f64; 3], String), ScreenAction> {
        match (self.pos, &self.dimension) {
            (Some(p), Some(d)) => Ok((p, d.clone())),
            _ => Err(ScreenAction::Toast("Join a world first".into())),
        }
    }

    fn open_edit(&mut self, name: &str, xyz: [f64; 3], dimension: String, id: Option<String>) -> ScreenAction {
        let values = [name.into(), fmt_coord(xyz[0]), fmt_coord(xyz[1]), fmt_coord(xyz[2]), dimension];
        let cursors = std::array::from_fn(|i| values[i].len());
        self.mode = Mode::Edit { values, field: 0, cursors, anchors: [None; 5], id };
        self.edit_hits.borrow_mut().1.iter_mut().for_each(Vec::clear);
        self.error = None;
        ScreenAction::None
    }

    fn add_current(&mut self) -> ScreenAction {
        match self.world_prefill() {
            Ok((p, d)) => self.open_edit("New location", p, d, None),
            Err(a) => a,
        }
    }

    fn add_looked_at(&mut self) -> ScreenAction {
        let Some(b) = self.target_block else {
            return ScreenAction::Toast("Look at a loaded block within reach".into());
        };
        match self.world_prefill() {
            Ok((_, d)) => self.open_edit("Look location", [b[0] as f64, b[1] as f64, b[2] as f64], d, None),
            Err(a) => a,
        }
    }

    pub fn teleport_id(&self, id: &str) -> ScreenAction {
        if !self.load_ok {
            return ScreenAction::Toast("Cannot load locations".into());
        }
        match self.listed.iter().position(|l| l.id == id) {
            Some(i) => self.teleport(i),
            None => ScreenAction::Toast(if id == "spawn" { "World spawn unknown; server supplied no spawn location" } else { "Choose a location from this world/server" }.into()),
        }
    }

    pub fn start_add(&mut self) -> ScreenAction {
        self.mode = Mode::Add(0);
        self.error = None;
        ScreenAction::None
    }

    fn teleport(&self, i: usize) -> ScreenAction {
        let Some(l) = self.listed.get(i) else {
            return ScreenAction::Toast("Choose a location from this world/server".into());
        };
        if l.scope != self.scope {
            return ScreenAction::Toast("Saved location belongs to another world/server".into());
        }
        let Some(dim) = self.dimension.as_ref().filter(|_| self.pos.is_some()) else {
            return ScreenAction::Toast("Join a world first".into());
        };
        if &l.dimension != dim {
            return ScreenAction::Toast(format!("Location belongs to {}; change dimension first", l.dimension));
        }
        if !world::tp_bounds_ok(l.x, l.y, l.z) {
            return ScreenAction::Toast("Location outside vanilla teleport bounds".into());
        }
        if let Some((min_y, height)) = self.build_height {
            if !world::tp_height_ok(l.y, min_y, min_y + height) {
                return ScreenAction::Toast("Location outside this dimension's build height".into());
            }
        }
        ScreenAction::Send(format!("/tp @s {} {} {}", l.x, l.y, l.z))
    }

    fn look_at(&mut self, i: usize) -> ScreenAction {
        let Some(l) = self.listed.get(i) else {
            return ScreenAction::Toast("Choose a location from this world/server".into());
        };
        if l.scope != self.scope {
            return ScreenAction::Toast("Saved location belongs to another world/server".into());
        }
        let (Some(pos), Some(yaw)) = (self.pos, self.yaw) else {
            return ScreenAction::Toast("Join a world first".into());
        };
        if Some(&l.dimension) != self.dimension.as_ref() {
            return ScreenAction::Toast(format!("Location belongs to {}; change dimension first", l.dimension));
        }
        let Some(height) = self.eye_height else {
            return ScreenAction::Toast("Player eye position unavailable".into());
        };
        let eye = [pos[0], pos[1] + height as f64, pos[2]];
        match super::look::look_rotation(eye, [l.x, l.y, l.z], yaw) {
            Ok(rot) => {
                self.pending_look = Some(rot);
                ScreenAction::Close
            }
            Err(e) => ScreenAction::Toast(e),
        }
    }

    fn edit(&mut self, i: usize) -> ScreenAction {
        let l = self.listed[i].clone();
        self.open_edit(&l.name, [l.x, l.y, l.z], l.dimension.clone(), Some(l.id.clone()))
    }

    // --- edit mode -----------------------------------------------------------

    fn save_edit(&mut self) -> ScreenAction {
        let Mode::Edit { values, id, field, .. } = &mut self.mode else {
            return ScreenAction::None;
        };
        if !self.load_ok {
            return ScreenAction::Toast("Cannot save: locations failed to load".into());
        }
        *field=0;
        let name = values[0].trim();
        if let Err(e) = storage::text(name, "Location name", 128) {
            self.error = Some(e.to_string());
            return ScreenAction::None;
        }
        let mut xyz = [0.0; 3];
        for (i, slot) in xyz.iter_mut().enumerate() {
            match values[i + 1].trim().parse::<f64>() {
                Ok(v) if v.is_finite() => *slot = v,
                _ => {
                    self.error = Some(format!("{} must be finite", LABELS[i + 1]));
                    return ScreenAction::None;
                }
            }
        }
        let dimension = values[4].clone();
        if !valid_dimension(&dimension) {
            self.error = Some("Enter a namespaced dimension ID".into());
            return ScreenAction::None;
        }
        let id = id.clone().unwrap_or_else(|| new_id(name, xyz, &dimension));
        let draft = SavedLocation {
            id,
            name: name.to_string(),
            x: xyz[0],
            y: xyz[1],
            z: xyz[2],
            dimension,
            scope: self.scope.clone(),
        };
        // Roll back memory if the disk write fails (disk is the source of truth).
        let backup = self.locations.records.clone();
        if let Err(e) = self.locations.put(draft.clone()) {
            self.error = Some(e.to_string());
            return ScreenAction::None;
        }
        if let Err(e) = self.locations.save(self.files) {
            self.locations.records = backup;
            return ScreenAction::Toast(format!("Cannot save location: {e}"));
        }
        self.mode = Mode::List;
        self.error = None;
        self.rebuild();
        ScreenAction::Toast(format!("Saved location {}", draft.name))
    }

    fn cancel_edit(&mut self) {
        self.mode = Mode::List;
        self.error = None;
    }

    // --- confirm mode ----------------------------------------------------------

    fn confirm_delete(&mut self) -> ScreenAction {
        let Mode::Confirm { index, .. } = self.mode else {
            return ScreenAction::None;
        };
        let Some(l) = self.listed.get(index) else {
            self.mode = Mode::List;
            return ScreenAction::None;
        };
        if !self.load_ok {
            return ScreenAction::Toast("Cannot save: locations failed to load".into());
        }
        let (scope, id) = (l.scope.clone(), l.id.clone());
        let backup = self.locations.records.clone();
        if let Err(e) = self.locations.remove(&scope, &id) {
            return ScreenAction::Toast(e.to_string());
        }
        if let Err(e) = self.locations.save(self.files) {
            self.locations.records = backup;
            return ScreenAction::Toast(format!("Cannot delete location: {e}"));
        }
        self.mode = Mode::List;
        self.rebuild();
        ScreenAction::None
    }

    pub fn selected_text(&self) -> Option<String> {
        let Mode::Edit { values, field, cursors, anchors, .. } = &self.mode else { return None };
        let anchor = anchors[*field].unwrap_or(cursors[*field]);
        let range = cursors[*field].min(anchor)..cursors[*field].max(anchor);
        Some(values[*field][range].to_owned())
    }

    pub fn cut_selection(&mut self) {
        self.edit_drag = None;
        if let Mode::Edit { values, field, cursors, anchors, .. } = &mut self.mode {
            let range = edit_selection(cursors[*field], anchors[*field]);
            cursors[*field] = range.start;
            values[*field].replace_range(range, "");
            anchors[*field] = None;
            self.edit_hits.borrow_mut().1[*field].clear();
        }
    }

    // --- clipboard -------------------------------------------------------------

    /// Coordinator calls this with `clipboard_text()` read inside the V key hook.
    pub fn paste(&mut self, text: &str) -> ScreenAction {
        self.edit_drag = None;
        if let Mode::Edit { values, field, cursors, anchors, .. } = &mut self.mode {
            replace_edit(&mut values[*field], &mut cursors[*field], &mut anchors[*field], text);
            self.edit_hits.borrow_mut().1[*field].clear();
            return ScreenAction::None;
        }
        if matches!(self.mode, Mode::Confirm { .. }) {
            return ScreenAction::None;
        }
        let coords = match parse_location_coordinates(text) {
            Ok(c) => c,
            Err(e) => {
                self.error = Some(e);
                return ScreenAction::None;
            }
        };
        match self.world_prefill() {
            Ok((_, d)) => self.open_edit("New location", coords, d, None),
            Err(a) => a,
        }
    }

    // --- contract --------------------------------------------------------------

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        self.edit_drag = None;
        let shift = modifiers & 1 != 0;
        let primary = modifiers & if cfg!(target_os = "macos") { 10 } else { 2 } != 0 && modifiers & 4 == 0;
        let edit_primary = modifiers & if cfg!(target_os = "macos") { 10 } else { 2 } != 0 && modifiers & 4 == 0;
        let key = if primary && !shift && key == "key.keyboard.w" { "key.keyboard.escape" } else { key };
        let has = !self.listed.is_empty();
        match &mut self.mode {
            Mode::List => match key {
                "key.keyboard.escape" => ScreenAction::Back,
                "key.keyboard.1" if primary => ScreenAction::Back,
                "key.keyboard.3" if primary => ScreenAction::Open("macros"),
                "key.keyboard.n" if primary && !shift => self.start_add(),
                "key.keyboard.e" if primary && !shift && has => self.edit(self.selected),
                "key.keyboard.d" if primary && shift => self.delete_selected(),
                "key.keyboard.enter" | "key.keyboard.keypad.enter" if has && modifiers == 0 => self.actions(),
                "key.keyboard.backspace" => {
                    self.query.pop();
                    self.selected = 0;
                    self.rebuild();
                    ScreenAction::None
                }
                "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.tab" => {
                    self.scroll(if key == "key.keyboard.up" || (key == "key.keyboard.tab" && shift) { 1.0 } else { -1.0 });
                    ScreenAction::None
                }
                _ => ScreenAction::None,
            },
            Mode::Actions(sel) => match key {
                "key.keyboard.escape" => {
                    self.mode = Mode::List;
                    ScreenAction::None
                }
                "key.keyboard.e" if primary && !shift => self.edit(self.selected),
                "key.keyboard.d" if primary && shift => self.delete_selected(),
                "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" if modifiers == 0 => {
                    let action = *sel;
                    self.run_action(action)
                }
                "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.tab" => {
                    self.scroll(if key == "key.keyboard.up" || (key == "key.keyboard.tab" && shift) { 1. } else { -1. });
                    ScreenAction::None
                }
                _ => ScreenAction::None,
            },
            Mode::Add(sel) => match key {
                "key.keyboard.escape" => self.choose(4),
                "key.keyboard.l" if modifiers == 0 => self.choose(1),
                "key.keyboard.c" if modifiers == 0 => self.choose(2),
                "key.keyboard.v" if modifiers == 0 => self.choose(3),
                "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" if modifiers == 0 => {
                    let i = *sel;
                    self.choose(i)
                }
                "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.tab" => {
                    *sel = (*sel + if key == "key.keyboard.up" || (key == "key.keyboard.tab" && shift) { 4 } else { 1 }) % 5;
                    ScreenAction::None
                }
                _ => ScreenAction::None,
            },
            Mode::Edit { values, field, cursors, anchors, .. } => match key {
                "key.keyboard.escape" => {
                    self.cancel_edit();
                    ScreenAction::None
                }
                "key.keyboard.enter" | "key.keyboard.keypad.enter" if primary => self.save_edit(),
                "key.keyboard.tab" | "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.down" => {
                    *field = if shift { field.saturating_sub(1) } else { (*field + 1).min(4) };
                    ScreenAction::None
                }
                "key.keyboard.up" => {
                    *field = field.saturating_sub(1);
                    ScreenAction::None
                }
                _ => {
                    edit_key(&mut values[*field], &mut cursors[*field], &mut anchors[*field], key, edit_primary, shift);
                    self.edit_hits.borrow_mut().1[*field].clear();
                    ScreenAction::None
                }
            },
            Mode::Confirm { sel, .. } => match key {
                "key.keyboard.escape" => {
                    self.mode = Mode::List;
                    ScreenAction::None
                }
                "key.keyboard.enter" | "key.keyboard.keypad.enter" if primary && !shift => self.confirm_delete(),
                "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.tab" => {
                    *sel = 1 - *sel;
                    ScreenAction::None
                }
                "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" if modifiers == 0 => {
                    if *sel == 1 {
                        self.confirm_delete()
                    } else {
                        self.mode = Mode::List;
                        ScreenAction::None
                    }
                }
                _ => ScreenAction::None,
            },
        }
    }

    pub fn ch(&mut self, c: char) {
        self.edit_drag = None;
        if c.is_control() {
            return;
        }
        if matches!(self.mode, Mode::List) && self.query.encode_utf16().count() + c.len_utf16() <= 256 {
            self.query.push(c);
            self.selected = 0;
            self.rebuild();
        } else if let Mode::Edit { values, field, cursors, anchors, .. } = &mut self.mode {
            replace_edit(&mut values[*field], &mut cursors[*field], &mut anchors[*field], &c.to_string());
            self.edit_hits.borrow_mut().1[*field].clear();
        }
    }

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        self.edit_drag = None;
        match self.mode {
            Mode::List => {
                let (panel, step, count) = palette(size);
                let [x, y, w, h] = panel;
                let tabs = [x + 10., y + 54., w - 20., 20.];
                if in_rect(mouse, cell(tabs, 3, 0)) {
                    return ScreenAction::Back;
                }
                if in_rect(mouse, cell(tabs, 3, 2)) {
                    return ScreenAction::Open("macros");
                }
                let first = (self.selected + 1).saturating_sub(count);
                for i in 0..count.min(self.listed.len() - first) {
                    if in_rect(mouse, location_row(panel, step, i)) {
                        self.selected = first + i;
                        return self.actions();
                    }
                }
                let footer = [x + 10., y + h - 26., w - 20., 20.];
                for i in 0..4 {
                    if in_rect(mouse, cell(footer, 4, i)) {
                        return match i {
                            0 => self.start_add(),
                            _ if self.listed.is_empty() => ScreenAction::None,
                            1 => self.look_at(self.selected),
                            2 => self.edit(self.selected),
                            _ => self.delete_selected(),
                        };
                    }
                }
                ScreenAction::None
            }
            Mode::Actions(sel) => {
                let (panel, rows) = action_menu(size, sel);
                for (row, i) in rows.enumerate() {
                    if let Some(index) = ACTIONS[i].0 {
                        if in_rect(mouse, action_row(panel, row)) {
                            return self.run_action(index);
                        }
                    }
                }
                ScreenAction::None
            }
            Mode::Add(_) => {
                for i in 0..5 {
                    if in_rect(mouse, source_rect(size, i)) {
                        return self.choose(i);
                    }
                }
                ScreenAction::None
            }
            Mode::Edit { .. } => {
                let panel = edit_layout(size);
                for i in 0..5 {
                    if in_rect(mouse, field_rect(panel, i)) {
                        if let Mode::Edit { field, cursors, anchors, .. } = &mut self.mode {
                            *field = i;
                            let hits = self.edit_hits.borrow();
                            if hits.0 == size {
                                if let Some(&(pos, _)) = hits.1[i].iter().min_by(|a, b| (a.1 - mouse[0]).abs().total_cmp(&(b.1 - mouse[0]).abs())) {
                                    cursors[i] = pos;
                                    anchors[i] = Some(pos);
                                    self.edit_drag = Some(i);
                                }
                            }
                        }
                        return ScreenAction::None;
                    }
                }
                let (save, cancel) = edit_buttons(panel);
                if in_rect(mouse, save) {
                    return self.save_edit();
                }
                if in_rect(mouse, cancel) {
                    self.cancel_edit();
                }
                ScreenAction::None
            }
            Mode::Confirm { .. } => {
                for c in 0..2 {
                    if in_rect(mouse, cell(confirm_row(size), 2, c)) {
                        if let Mode::Confirm { sel, .. } = &mut self.mode {
                            *sel = c;
                        }
                        return if c == 1 {
                            self.confirm_delete()
                        } else {
                            self.mode = Mode::List;
                            ScreenAction::None
                        };
                    }
                }
                ScreenAction::None
            }
        }
    }

    /// Forward pointer motion while the primary button is held, using draw coordinates.
    pub fn drag(&mut self, mouse: [f32; 2], size: [f32; 2]) {
        let Some(i) = self.edit_drag else { return };
        let Mode::Edit { field, cursors, .. } = &mut self.mode else { self.edit_drag = None; return };
        if *field != i { self.edit_drag = None; return; }
        let hits = self.edit_hits.borrow();
        if hits.0 == size {
            if let Some(&(pos, _)) = hits.1[i].iter().min_by(|a, b| (a.1 - mouse[0]).abs().total_cmp(&(b.1 - mouse[0]).abs())) {
                cursors[i] = pos;
            }
        }
    }

    /// Forward primary-button release, including releases outside the editor.
    pub fn release(&mut self) {
        self.edit_drag = None;
    }

    pub fn scroll(&mut self, delta: f64) {
        if matches!(self.mode, Mode::List) {
            self.selected = moved(self.selected, self.listed.len(), delta);
        } else if let Mode::Actions(sel) = &mut self.mode {
            if delta != 0. {
                *sel = (*sel + if delta > 0. { 3 } else { 1 }) % 4;
            }
        }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        match &self.mode {
            Mode::List => {
                let (panel, step, count) = palette(size);
                let [x, y, w, h] = panel;
                draw_panel(d, panel);
                title(d, panel, "Locations");
                input(d, [x + 10., y + 29., w - 20., 20.], &self.query, true, now_ms);
                tabs(d, [x + 10., y + 54., w - 20., 20.], mouse, 1);
                let first = (self.selected + 1).saturating_sub(count);
                for (i, l) in self.listed.iter().skip(first).take(count).enumerate() {
                    let label = format!("{} · {} {} {} · {}", l.name, l.x, l.y, l.z, l.dimension);
                    button(d, location_row(panel, step, i), &label, mouse, first + i == self.selected, true);
                }
                if self.listed.is_empty() {
                    d.text("No locations", [x + 10., y + 84.], MUTED, false);
                }
                for (i, label) in ["Add · Ctrl+N", "Look", "Edit · Ctrl+E", "Delete… · Ctrl+Shift+D"].iter().enumerate() {
                    button(d, cell([x + 10., y + h - 26., w - 20., 20.], 4, i), label, mouse, false, i == 0 || !self.listed.is_empty());
                }
            }
            Mode::Actions(sel) => {
                let (panel, rows) = action_menu(size, *sel);
                let [x, y, w, h] = panel;
                draw_panel(d, panel);
                d.text("Actions", [x + 5., y + 5.], TEXT, false);
                for (row, i) in rows.enumerate() {
                    let r = action_row(panel, row);
                    let (index, label, key) = ACTIONS[i];
                    if let Some(index) = index {
                        button(d, r, "", mouse, index == *sel, true);
                        let key = fit(d, key, (w - 26.) * 2. / 3.);
                        let right = x + w - 10. - d.text_width(&key);
                        d.text(&fit(d, label, right - x - 18.), [x + 10., r[1] + 6.], TEXT, false);
                        d.text(&key, [right, r[1] + 6.], MUTED, false);
                    } else {
                        d.text(label, [x + 10., r[1] + 6.], MUTED, false);
                    }
                }
                d.text(&fit(d, "↑↓ / Tab Navigate · Enter Run · Esc Back", w - 10.), [x + 5., y + h - 12.], MUTED, false);
            }
            Mode::Add(sel) => {
                let [x, y, w, _] = source_rect(size, 0);
                title(d, [x, y - 28., w, 20.], "Add location");
                for (i, label) in [
                    "Looked-at block or current · Enter",
                    "Look at block · L · Within reach",
                    "Custom coordinates · C · Starts at current",
                    "Clipboard coordinates · Ctrl+V · X Y Z or X, Y, Z",
                    "Cancel · Esc / Ctrl+W",
                ]
                .iter()
                .enumerate()
                {
                    button(d, source_rect(size, i), label, mouse, i == *sel, true);
                }
            }
            Mode::Edit { values, field, cursors, anchors, .. } => {
                let panel = edit_layout(size);
                let mut hits = self.edit_hits.borrow_mut();
                hits.0 = size;
                for i in 0..5 {
                    let r = field_rect(panel, i);
                    d.text(LABELS[i], [(r[0] - 60.).max(2.), r[1] + 6.], TEXT, false);
                    edit_input(d, r, &values[i], cursors[i], anchors[i], i == *field, now_ms, &mut hits.1[i]);
                }
                let (save, cancel) = edit_buttons(panel);
                button(d, save, "Save", mouse, false, true);
                button(d, cancel, "Cancel", mouse, false, true);
                let hints = fit(d, "Ctrl+Enter Save · Tab Next · Esc / Ctrl+W Cancel", size[0] - 20.);
                d.text(&hints, [10., size[1] - 20.], MUTED, false);
            }
            Mode::Confirm { index, sel } => {
                confirm(
                    d,
                    size,
                    mouse,
                    *sel,
                    &format!("Delete location {}?", self.listed[*index].name),
                    "This permanently deletes this saved location. Other worlds are not changed.",
                );
            }
        }
        if let Some(e) = &self.error {
            let bottom = match self.mode {
                Mode::Add(_) => source_rect(size, 0)[1] + 152.,
                Mode::Edit { .. } => size[1] - 24.,
                _ => size[1],
            };
            error_line(d, [size[0], bottom], e);
        }
    }
}

// The host has no clipboard-write action. Keep the existing Look command.
const ACTIONS: [(Option<usize>, &str, &str); 6] = [
    (None, "Location", ""),
    (Some(0), "Teleport", "Enter"),
    (Some(1), "Edit location", "Ctrl+E"),
    (None, "More", ""),
    (Some(2), "Look", ""),
    (Some(3), "Delete location (confirm)", "Ctrl+Shift+D"),
];

fn action_menu([w, h]: [f32; 2], sel: usize) -> ([f32; 4], std::ops::Range<usize>) {
    let width = (w - 8.).clamp(1., 360.);
    let count = (((h - 48.) / 22.) as usize).clamp(1, ACTIONS.len());
    let height = 36. + count as f32 * 22.;
    let first = ([2usize, 3, 5, 6][sel]).saturating_sub(count);
    ([(w - width) / 2., ((h - height) / 2.).max(0.), width, height], first..first + count)
}

fn action_row([x, y, w, _]: [f32; 4], i: usize) -> [f32; 4] {
    [x + 4., y + 17. + i as f32 * 22., (w - 8.).max(1.), 20.]
}

fn palette(size: [f32; 2]) -> ([f32; 4], f32, usize) {
    let w = (size[0] - 16.).clamp(1., 560.);
    let step = if size[1] < 240. { 24. } else { 30. };
    let count = ((size[1] - 121.) / step).floor().clamp(1., 9.);
    let h = (117. + count * step).min(size[1]);
    ([(size[0] - w) / 2., (size[1] - h) / 2., w, h], step, count as usize)
}

fn location_row([x, y, w, _]: [f32; 4], step: f32, i: usize) -> [f32; 4] {
    [x + 10., y + 80. + step * i as f32, w - 20., step - 2.]
}

fn source_rect([w, h]: [f32; 2], i: usize) -> [f32; 4] {
    let width = (w - 20.).clamp(1., 360.);
    [(w - width) / 2., ((h - 152.) / 2.).max(28.) + 26. * i as f32, width, 20.]
}

fn edit_layout([w, h]: [f32; 2]) -> [f32; 4] {
    let width = (w - 70.).clamp(1., 360.);
    let step = ((h - 80.) / 5.).floor().clamp(20., 28.);
    [(w - width) / 2., ((h - step * 5. - 60.) / 2.).max(16.), width, step]
}

fn field_rect([x, y, w, step]: [f32; 4], i: usize) -> [f32; 4] {
    [x, y + step * i as f32, w, 20.]
}

fn edit_buttons(panel: [f32; 4]) -> ([f32; 4], [f32; 4]) {
    let row = field_rect(panel, 5);
    (cell(row, 2, 0), cell(row, 2, 1))
}

fn edit_selection(cursor: usize, anchor: Option<usize>) -> std::ops::Range<usize> {
    let anchor = anchor.unwrap_or(cursor);
    anchor.min(cursor)..anchor.max(cursor)
}

fn replace_edit(value: &mut String, cursor: &mut usize, anchor: &mut Option<usize>, text: &str) {
    let range = edit_selection(*cursor, *anchor);
    let remaining = value.encode_utf16().count() - value[range.clone()].encode_utf16().count();
    let mut accepted = String::new();
    let mut available = 128usize.saturating_sub(remaining);
    for c in text.chars().filter(|c| !c.is_control()) {
        if c.len_utf16() > available { break; }
        available -= c.len_utf16();
        accepted.push(c);
    }
    if accepted.is_empty() { return; }
    value.replace_range(range.clone(), &accepted);
    *cursor = range.start + accepted.len();
    *anchor = None;
}

fn edit_word(value: &str, cursor: usize, forward: bool) -> usize {
    if forward {
        let rest = &value[cursor..];
        let word = rest.find(' ').unwrap_or(rest.len());
        cursor + word + rest[word..].bytes().take_while(|b| *b == b' ').count()
    } else {
        let rest = value[..cursor].trim_end_matches(' ');
        rest.rfind(' ').map_or(0, |i| i + 1)
    }
}

fn edit_key(value: &mut String, cursor: &mut usize, anchor: &mut Option<usize>, key: &str, primary: bool, shift: bool) {
    let selection = edit_selection(*cursor, *anchor);
    if primary && key == "key.keyboard.a" {
        *anchor = Some(0);
        *cursor = value.len();
    } else if matches!(key, "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.home" | "key.keyboard.end") {
        let forward = key == "key.keyboard.right";
        let next = match key {
            "key.keyboard.home" => 0,
            "key.keyboard.end" => value.len(),
            _ if primary => edit_word(value, *cursor, forward),
            "key.keyboard.left" => value[..*cursor].char_indices().last().map_or(0, |(i, _)| i),
            _ => *cursor + value[*cursor..].chars().next().map_or(0, char::len_utf8),
        };
        if shift { anchor.get_or_insert(*cursor); } else { *anchor = None; }
        *cursor = next;
    } else if matches!(key, "key.keyboard.backspace" | "key.keyboard.delete") {
        let backwards = key == "key.keyboard.backspace";
        let range = if !selection.is_empty() { selection } else if primary {
            let other = edit_word(value, *cursor, !backwards);
            other.min(*cursor)..other.max(*cursor)
        } else if backwards {
            value[..*cursor].char_indices().last().map_or(0, |(i, _)| i)..*cursor
        } else {
            *cursor..*cursor + value[*cursor..].chars().next().map_or(0, char::len_utf8)
        };
        *cursor = range.start;
        value.replace_range(range, "");
        *anchor = None;
    }
}

fn edit_input(d: &mut dyn mod_api::DrawContext, r: [f32; 4], value: &str, cursor: usize, anchor: Option<usize>, focused: bool, now: u64, hits: &mut Vec<(usize, f32)>) {
    let [x, y, w, h] = r;
    d.fill(r, BTN);
    if focused {
        d.fill([x, y, w, 1.], ACCENT);
        d.fill([x, y + h - 1., w, 1.], ACCENT);
    }
    let width = (w - 10.).max(0.);
    let mut start = 0;
    while start < cursor && d.text_width(&value[start..cursor]) > width {
        start += value[start..].chars().next().unwrap().len_utf8();
    }
    let mut end = start;
    for (i, c) in value[start..].char_indices() {
        let next = start + i + c.len_utf8();
        if d.text_width(&value[start..next]) > width { break; }
        end = next;
    }
    hits.clear();
    hits.push((start, x + 5.));
    for (i, c) in value[start..end].char_indices() {
        let pos = start + i + c.len_utf8();
        hits.push((pos, x + 5. + d.text_width(&value[start..pos])));
    }
    let selection = edit_selection(cursor, anchor);
    let left = selection.start.clamp(start, end);
    let right = selection.end.clamp(start, end);
    if focused && left < right {
        let a = x + 5. + d.text_width(&value[start..left]);
        let b = x + 5. + d.text_width(&value[start..right]);
        d.fill([a, y + 4., b - a, 12.], ACCENT);
    }
    d.text(&value[start..end], [x + 5., y + 6.], TEXT, false);
    if focused && now / 500 % 2 == 0 && cursor <= end {
        d.fill([x + 5. + d.text_width(&value[start..cursor]), y + 4., 1., 12.], TEXT);
    }
}

// Shared with the macro screens. Kotlin uses four-pixel gutters here.
pub(super) fn cell([x, y, w, h]: [f32; 4], n: usize, i: usize) -> [f32; 4] {
    let stride = ((w + 4.) / n as f32).floor();
    [x + stride * i as f32, y, (stride - 4.).max(1.), h]
}

pub(super) fn moved(index: usize, len: usize, delta: f64) -> usize {
    if delta > 0. {
        index.saturating_sub(1)
    } else if delta < 0. {
        (index + 1).min(len.saturating_sub(1))
    } else {
        index
    }
}

pub(super) fn tabs(d: &mut dyn mod_api::DrawContext, row: [f32; 4], mouse: [f32; 2], active: usize) {
    for (i, name) in ["All", "Locations", "Macros"].iter().enumerate() {
        let prefix = if active == i { "• " } else { "" };
        button(d, cell(row, 3, i), &format!("{prefix}{name} · Ctrl+{}", i + 1), mouse, i == active, true);
    }
}

pub(super) fn input(d: &mut dyn mod_api::DrawContext, r: [f32; 4], text: &str, focused: bool, now: u64) -> [f32; 2] {
    let [x, y, w, h] = r;
    d.fill(r, BTN);
    if focused {
        d.fill([x, y, w, 1.], ACCENT);
        d.fill([x, y + h - 1., w, 1.], ACCENT);
    }
    let capacity = (((h - 8.) / 10.) as usize).max(1);
    // The host edits at the end. Walk backwards only as far as the visible rows.
    let mut lines = Vec::new();
    let mut rest = text;
    while lines.len() < capacity {
        let mut start = rest.len();
        for (i, _) in rest.char_indices().rev() {
            if d.text_width(&rest[i..]) > w - 10. {
                break;
            }
            start = i;
        }
        lines.push(&rest[start..]);
        if start == 0 || start == rest.len() {
            break;
        }
        rest = &rest[..start];
    }
    let mut caret = [x + 5., y + 6.];
    for (i, line) in lines.iter().rev().enumerate() {
        caret = [x + 5. + d.text_width(line), y + 6. + 10. * i as f32];
        d.text(line, [x + 5., caret[1]], TEXT, false);
    }
    if focused && now / 500 % 2 == 0 {
        d.fill([caret[0], caret[1] - 2., 1., 12.], TEXT);
    }
    caret
}

pub(super) fn details(d: &mut dyn mod_api::DrawContext, [x, y, w, h]: [f32; 4], text: &str, color: u32) {
    let mut top = y;
    for mut line in text.split('\n') {
        loop {
            if top + 9. > y + h {
                return;
            }
            let part = fit(d, line, w);
            if part.is_empty() && !line.is_empty() {
                return;
            }
            let end = if part.len() < line.len() { part.rfind(' ').filter(|i| *i > 0).unwrap_or(part.len()) } else { part.len() };
            d.text(&line[..end], [x, top], color, false);
            top += 9.;
            line = line[end..].trim_start();
            if line.is_empty() {
                break;
            }
        }
    }
}

pub(super) fn confirm_row([w, h]: [f32; 2]) -> [f32; 4] {
    let width = (w - 16.).clamp(1., 420.);
    [(w - width) / 2. + 10., h / 2. + 12., width - 20., 20.]
}

pub(super) fn confirm(d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], sel: usize, question: &str, explanation: &str) {
    let row = confirm_row(size);
    let [x, y, w, _] = row;
    draw_panel(d, [x - 10., y - 72., w + 20., 120.]);
    details(d, [x, y - 62., w, 56.], &format!("{question}\n\n{explanation}"), TEXT);
    for (i, label) in ["Cancel", "Delete"].iter().enumerate() {
        button(d, cell(row, 2, i), label, mouse, i == sel, true);
    }
    details(d, [x, y + 24., w, 20.], "Tab Focus · Enter Press focused button · Ctrl+Enter Delete · Esc Cancel", MUTED);
}

/// Kotlin `location.x.toString()`-style prefill: integral coords keep a ".0".
fn fmt_coord(v: f64) -> String {
    if v.fract() == 0.0 && v.is_finite() {
        format!("{v:.1}")
    } else {
        format!("{v}")
    }
}

/// `[a-z0-9_.-]+:[a-z0-9/._-]+` (LocationEditScreen save validation).
pub fn valid_dimension(s: &str) -> bool {
    let Some((ns, path)) = s.split_once(':') else { return false };
    !ns.is_empty()
        && !path.is_empty()
        && !path.contains(':')
        && ns.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_.-".contains(&b))
        && path.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"/._-".contains(&b))
}

/// 64 hex chars fit the 128-char id cap and collisions need equal content AND
/// nanosecond). Upgrade to a host UUID read if one lands.
fn new_id(name: &str, xyz: [f64; 3], dimension: &str) -> String {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    storage::sha256_hex(format!("{name}|{}|{}|{}|{dimension}|{nanos}", xyz[0], xyz[1], xyz[2]).as_bytes())
}

/// AddLocationScreen.parseLocationCoordinates: ≤512 chars, no control chars
/// except \n\r, exactly three finite numbers, space- or single-comma-separated.
/// No exponent form (Kotlin's clipboard grammar omits it).
pub fn parse_location_coordinates(text: &str) -> Result<[f64; 3], String> {
    let msg = "Clipboard must contain exactly three finite coordinates: X Y Z or X, Y, Z";
    if text.chars().count() > 512 || text.chars().any(|c| c.is_control() && c != '\n' && c != '\r') {
        return Err(msg.into());
    }
    let trimmed = text.trim_matches([' ', '\n', '\r']);
    // Tokens separated by whitespace runs or whitespace + one comma + whitespace;
    // no leading/trailing separator (Kotlin's regex anchors both ends).
    let mut tokens: Vec<&str> = Vec::new();
    let mut rest = trimmed;
    loop {
        let end = rest.find([' ', ',', '\n', '\r']).unwrap_or(rest.len());
        if end == 0 {
            return Err(msg.into());
        }
        tokens.push(&rest[..end]);
        rest = &rest[end..];
        if rest.is_empty() {
            break;
        }
        let sep_end = rest
            .find(|c: char| c != ' ' && c != ',' && c != '\n' && c != '\r')
            .unwrap_or(rest.len());
        if rest[..sep_end].matches(',').count() > 1 {
            return Err(msg.into());
        }
        rest = &rest[sep_end..];
        if rest.is_empty() || tokens.len() >= 3 {
            return Err(msg.into());
        }
    }
    if tokens.len() != 3 {
        return Err(msg.into());
    }
    let mut out = [0.0; 3];
    for (i, t) in tokens.iter().enumerate() {
        if t.contains(['e', 'E']) || !super::look::valid_number(t) {
            return Err(msg.into());
        }
        let v: f64 = t.parse().map_err(|_| msg.to_string())?;
        if !v.is_finite() {
            return Err(msg.into());
        }
        out[i] = v;
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;
    use crate::storage::tests::MockFiles;

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn files() -> &'static MockFiles {
        Box::leak(Box::new(MockFiles::new()))
    }

    fn snap() -> world::Snapshot {
        world::Snapshot {
            in_world: true,
            position: Some([1.5, 64.0, -3.25]),
            eye_height: Some(1.62),
            yaw_pitch: Some((0.0, 0.0)),
            dimension: Some("minecraft:overworld".into()),
            build_height: Some((-64, 384)),
            target_block: Some(([10, 65, 10], "stone".into())),
            ..Default::default()
        }
    }

    fn screen(f: &'static MockFiles) -> LocationsScreen {
        LocationsScreen::new(f, "world".into(), &snap())
    }

    fn saved(f: &MockFiles) -> Vec<SavedLocation> {
        Locations::load(f).unwrap().records
    }

    #[test]
    fn clipboard_cut_and_paste_replace_selection() {
        let mut s = screen(Box::leak(Box::new(MockFiles::new())));
        s.add_current();
        s.key("key.keyboard.a", if cfg!(target_os = "macos") { 8 } else { 2 });
        assert!(!s.selected_text().unwrap().is_empty());
        s.cut_selection();
        assert_eq!(s.selected_text(), Some(String::new()));
        s.paste("雪😀");
        let Mode::Edit { values, .. } = &s.mode else { panic!() };
        assert_eq!(values[0], "雪😀");
    }

    #[test]
    fn edit_cursor_selection_and_unicode_limit() {
        let mut value = "ab😀 cd".to_string();
        let mut cursor = value.len();
        let mut anchor = None;
        edit_key(&mut value, &mut cursor, &mut anchor, "key.keyboard.left", true, false);
        assert_eq!(&value[cursor..], "cd");
        edit_key(&mut value, &mut cursor, &mut anchor, "key.keyboard.left", false, true);
        replace_edit(&mut value, &mut cursor, &mut anchor, "雪");
        assert_eq!(value, "ab😀雪cd");
        edit_key(&mut value, &mut cursor, &mut anchor, "key.keyboard.backspace", false, false);
        assert_eq!(value, "ab😀cd");
        edit_key(&mut value, &mut cursor, &mut anchor, "key.keyboard.a", true, false);
        replace_edit(&mut value, &mut cursor, &mut anchor, &"😀".repeat(65));
        assert_eq!(value.encode_utf16().count(), 128);
    }

    #[test]
    fn dimension_validation() {
        assert!(valid_dimension("minecraft:overworld"));
        assert!(valid_dimension("my_mod:the_nether"));
        assert!(valid_dimension("a:b/c.d_e-f"));
        assert!(!valid_dimension("overworld"));
        assert!(!valid_dimension(":overworld"));
        assert!(!valid_dimension("minecraft:"));
        assert!(!valid_dimension("Minecraft:overworld"));
        assert!(!valid_dimension("minecraft:over world"));
        assert!(!valid_dimension("a:b:c"));
    }

    #[test]
    fn clipboard_parse_matches_kotlin_grammar() {
        assert_eq!(parse_location_coordinates("1 2 3").unwrap(), [1.0, 2.0, 3.0]);
        assert_eq!(parse_location_coordinates(" 1.5, -2, +.5 \n").unwrap(), [1.5, -2.0, 0.5]);
        assert_eq!(parse_location_coordinates("1\n2\r3").unwrap(), [1.0, 2.0, 3.0]);
        assert_eq!(parse_location_coordinates("1 , 2 , 3").unwrap(), [1.0, 2.0, 3.0]);
        for bad in ["1 2", "1 2 3 4", "1,,2,3", "1 2 3; ", "nan 2 3", "1e3 2 3", "", "1\t2\t3"] {
            assert!(parse_location_coordinates(bad).is_err(), "{bad:?}");
        }
        assert!(parse_location_coordinates(&format!("{} 2 3", "9".repeat(512))).is_err());
    }

    #[test]
    fn add_current_prefills_from_snapshot_and_saves() {
        let f = files();
        let mut s = screen(f);
        assert_eq!(s.add_current(), ScreenAction::None);
        let Mode::Edit { values, .. } = &s.mode else { panic!("edit mode") };
        assert_eq!(values, &["New location".to_string(), "1.5".to_string(), "64.0".to_string(), "-3.25".to_string(), "minecraft:overworld".to_string()]);
        // Rename via field 0, then Ctrl+Enter saves.
        for _ in 0.."New location".chars().count() {
            s.key("key.keyboard.backspace", 0);
        }
        for c in "Home".chars() {
            s.ch(c);
        }
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::Toast("Saved location Home".into()));
        let recs = saved(f);
        assert_eq!(recs.len(), 1);
        assert_eq!(recs[0].name, "Home");
        assert_eq!(recs[0].x, 1.5);
        assert_eq!(recs[0].scope, "world");
        assert!(matches!(s.mode, Mode::List));
        assert_eq!(s.listed.len(), 1);
    }

    #[test]
    fn looked_at_uses_target_block() {
        let f = files();
        let mut s = screen(f);
        s.add_looked_at();
        let Mode::Edit { values, .. } = &s.mode else { panic!("edit mode") };
        assert_eq!(values[1], "10.0");
        assert_eq!(values[2], "65.0");
        // No target → fail closed.
        let mut s2 = LocationsScreen::new(f, "world".into(), &world::Snapshot { target_block: None, ..snap() });
        assert_eq!(s2.add_looked_at(), ScreenAction::Toast("Look at a loaded block within reach".into()));
    }

    #[test]
    fn invalid_save_shows_error_and_writes_nothing() {
        let f = files();
        let mut s = screen(f);
        s.add_current();
        // Focus dimension field (4) and break it.
        for _ in 0..4 {
            s.key("key.keyboard.tab", 0);
        }
        for _ in 0.."minecraft:overworld".chars().count() {
            s.key("key.keyboard.backspace", 0);
        }
        for c in "bad dimension".chars() {
            s.ch(c);
        }
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None);
        assert_eq!(s.error.as_deref(), Some("Enter a namespaced dimension ID"));
        assert!(saved(f).is_empty());
        assert!(f.get(storage::LOCATIONS_FILE).is_none());
        // Non-finite coordinate.
        s.key("key.keyboard.escape", 0);
        s.add_current();
        s.key("key.keyboard.tab", 0); // X field
        for _ in 0..3 {
            s.key("key.keyboard.backspace", 0);
        }
        for c in "nan".chars() {
            s.ch(c);
        }
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None);
        assert_eq!(s.error.as_deref(), Some("X must be finite"));
    }

    #[test]
    fn teleport_validates_dimension_bounds_height() {
        let f = files();
        let mut s = screen(f);
        // Seed one record through the edit flow.
        s.add_current();
        s.key("key.keyboard.enter", 2);
        // Teleport = action 2.
        assert_eq!(s.teleport(0), ScreenAction::Send("/tp @s 1.5 64 -3.25".into()));
        // Wrong dimension.
        s.listed[0].dimension = "minecraft:the_nether".into();
        assert!(matches!(s.teleport(0), ScreenAction::Toast(t) if t.contains("change dimension first")));
        s.listed[0].dimension = "minecraft:overworld".into();
        // Out of bounds.
        s.listed[0].x = 30_000_001.0;
        assert_eq!(s.teleport(0), ScreenAction::Toast("Location outside vanilla teleport bounds".into()));
        s.listed[0].x = 1.5;
        // Outside build height (max exclusive 320).
        s.listed[0].y = 320.0;
        assert_eq!(s.teleport(0), ScreenAction::Toast("Location outside this dimension's build height".into()));
    }

    #[test]
    fn spawn_lookup_respects_scope_and_teleport_validation() {
        let f = files();
        let mut store = Locations::default();
        let location = SavedLocation { id: "spawn".into(), name: "Spawn".into(), x: 1.0, y: 64.0, z: 2.0, dimension: "minecraft:overworld".into(), scope: "other".into() };
        store.put(location.clone()).unwrap();
        store.save(f).unwrap();
        assert!(matches!(screen(f).teleport_id("spawn"), ScreenAction::Toast(t) if t.contains("World spawn unknown")));
        store.put(SavedLocation { scope: "world".into(), ..location }).unwrap();
        store.save(f).unwrap();
        let mut s = screen(f);
        assert_eq!(s.teleport_id("spawn"), ScreenAction::Send("/tp @s 1 64 2".into()));
        s.listed[0].dimension = "minecraft:the_nether".into();
        assert!(matches!(s.teleport_id("spawn"), ScreenAction::Toast(t) if t.contains("change dimension first")));
    }

    #[test]
    fn refresh_guards_dimension_scope_and_title_transitions() {
        let f = files();
        let mut s = screen(f);
        s.add_current();
        s.key("key.keyboard.enter", 2);
        assert_eq!(s.look_at(0), ScreenAction::Close);
        let mut next = snap();
        next.dimension = Some("minecraft:the_nether".into());
        s.refresh("world", &next);
        assert!(s.pending_look.is_none());
        assert!(matches!(s.look_at(0), ScreenAction::Toast(t) if t.contains("change dimension")));
        assert!(matches!(s.teleport(0), ScreenAction::Toast(t) if t.contains("change dimension")));
        s.refresh("world", &snap());
        assert_eq!(s.look_at(0), ScreenAction::Close);
        s.refresh("other", &snap());
        assert!(s.pending_look.is_none());
        assert!(s.listed.is_empty());
        assert!(matches!(s.look_at(0), ScreenAction::Toast(_)));
        assert!(matches!(s.teleport(0), ScreenAction::Toast(_)));
        s.refresh("world", &snap());
        assert_eq!(s.look_at(0), ScreenAction::Close);
        s.refresh("world", &world::Snapshot { in_world: false, ..snap() });
        assert!(s.pending_look.is_none());
        assert!(matches!(s.look_at(0), ScreenAction::Toast(_)));
        assert!(matches!(s.teleport(0), ScreenAction::Toast(_)));
        assert!(matches!(s.add_current(), ScreenAction::Toast(_)));
        assert!(matches!(LocationsScreen::new(f, "world".into(), &world::Snapshot { in_world: false, ..snap() }).teleport(0), ScreenAction::Toast(_)));
    }

    #[test]
    fn look_rejects_foreign_scope_and_unknown_eye() {
        let mut s = screen(files());
        s.add_current();
        s.key("key.keyboard.enter", 2);
        s.listed[0].scope = "other".into();
        assert!(matches!(s.look_at(0), ScreenAction::Toast(t) if t.contains("another world/server")));
        assert!(matches!(s.teleport(0), ScreenAction::Toast(t) if t.contains("another world/server")));
        s.listed[0].scope = "world".into();
        s.eye_height = None;
        assert_eq!(s.look_at(0), ScreenAction::Toast("Player eye position unavailable".into()));
        assert!(s.pending_look.is_none());
    }

    #[test]
    fn look_queues_rotation() {
        let f = files();
        let mut s = screen(f);
        s.add_current();
        s.key("key.keyboard.enter", 2);
        assert_eq!(s.look_at(0), ScreenAction::Close); // Look
        assert!(s.pending_look.is_some());
    }

    #[test]
    fn delete_confirm_cancel_default_and_ctrl_enter() {
        let f = files();
        let mut s = screen(f);
        s.add_current();
        s.key("key.keyboard.enter", 2);
        assert_eq!(saved(f).len(), 1);
        // Delete = action 5 → confirm mode, Cancel focused.
        assert_eq!(s.delete_selected(), ScreenAction::None);
        assert!(matches!(s.mode, Mode::Confirm { sel: 0, .. }));
        // Plain Enter activates Cancel.
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert!(matches!(s.mode, Mode::List));
        assert_eq!(saved(f).len(), 1);
        // Ctrl+Enter confirms.
        s.delete_selected();
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::None);
        assert!(matches!(s.mode, Mode::List));
        assert!(saved(f).is_empty());
        // Esc cancels too.
        s.add_current();
        s.key("key.keyboard.enter", 2);
        s.delete_selected();
        s.key("key.keyboard.escape", 0);
        assert_eq!(saved(f).len(), 1);
    }

    #[test]
    fn failed_load_refuses_saves() {
        let f = files();
        f.put(storage::LOCATIONS_FILE, vec![0xFF; 32]); // garbage magic
        let mut s = screen(f);
        assert!(!s.load_ok);
        assert!(s.error.is_some());
        s.mode = Mode::Edit { values: ["x".into(), "1".into(), "2".into(), "3".into(), "minecraft:overworld".into()], field: 0, cursors: [1, 1, 1, 1, 19], anchors: [None; 5], id: None };
        assert_eq!(s.key("key.keyboard.enter", 2), ScreenAction::Toast("Cannot save: locations failed to load".into()));
    }

    #[test]
    fn paste_prefills_and_rejects_bad_text() {
        let f = files();
        let mut s = screen(f);
        assert_eq!(s.paste("100, 64, -100"), ScreenAction::None);
        let Mode::Edit { values, .. } = &s.mode else { panic!("edit mode") };
        assert_eq!(values[1], "100.0");
        assert_eq!(values[3], "-100.0");
        s.key("key.keyboard.escape", 0);
        assert_eq!(s.paste("garbage"), ScreenAction::None);
        assert!(s.error.is_some());
        assert!(matches!(s.mode, Mode::List));
    }

    #[test]
    fn edit_existing_keeps_id() {
        let f = files();
        let mut s = screen(f);
        s.add_current();
        s.key("key.keyboard.enter", 2);
        let id = saved(f)[0].id.clone();
        s.edit(0); // Edit
        let Mode::Edit { id: editing, .. } = &s.mode else { panic!("edit mode") };
        assert_eq!(editing.as_deref(), Some(id.as_str()));
        s.ch('!'); // name field focused
        s.key("key.keyboard.enter", 2);
        let recs = saved(f);
        assert_eq!(recs.len(), 1);
        assert_eq!(recs[0].id, id);
        assert_eq!(recs[0].name, "New location!");
    }

    #[test]
    fn picker_and_action_shortcuts() {
        let mut s = screen(files());
        s.start_add();
        s.key("key.keyboard.enter", 0);
        assert!(matches!(&s.mode,Mode::Edit{values,..} if values[0]=="Look location"));
        s.key("key.keyboard.w", 2);
        s.target_block = None;
        s.start_add();
        s.key("key.keyboard.enter", 0);
        assert!(matches!(&s.mode,Mode::Edit{values,..} if values[0]=="New location"));
        s.key("key.keyboard.enter", 2);
        s.ch('N');
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert!(matches!(s.mode, Mode::Actions(0)));
        s.key("key.keyboard.tab", 1);
        s.key("key.keyboard.enter", 0);
        assert!(matches!(s.mode, Mode::Confirm { sel: 0, .. }));
        s.key("key.keyboard.enter", 3);
        assert_eq!(s.listed.len(), 1);
    }

    #[test]
    fn shifted_down_moves_forward_in_picker_and_actions() {
        let mut s = screen(files());
        s.start_add();
        s.key("key.keyboard.down", 1);
        assert!(matches!(s.mode, Mode::Add(1)));
        s.mode = Mode::Actions(0);
        s.key("key.keyboard.down", 1);
        assert!(matches!(s.mode, Mode::Actions(1)));
        s.key("key.keyboard.tab", 1);
        assert!(matches!(s.mode, Mode::Actions(0)));
    }

    #[test]
    fn click_add_and_field_focus() {
        let f = files();
        let mut s = screen(f);
        let ([x, y, _, h], _, _) = palette(SIZE);
        s.click([x + 15., y + h - 20.], SIZE);
        assert!(matches!(s.mode, Mode::Add(0)));
        let add = source_rect(SIZE, 2);
        s.click([add[0] + 5., add[1] + 5.], SIZE);
        assert!(matches!(s.mode, Mode::Edit { .. }));
        let panel = edit_layout(SIZE);
        let r = field_rect(panel, 2);
        s.click([r[0] + 5.0, r[1] + 5.0], SIZE);
        let Mode::Edit { field, .. } = &s.mode else { panic!() };
        assert_eq!(*field, 2);
        let (save, _) = edit_buttons(panel);
        assert_eq!(s.click([save[0] + 5.0, save[1] + 5.0], SIZE), ScreenAction::Toast("Saved location New location".into()));
    }

    #[test]
    fn mouse_drag_selects_unicode_and_stops_on_release() {
        let mut s = screen(files());
        s.add_current();
        s.key("key.keyboard.a", if cfg!(target_os = "macos") { 8 } else { 2 });
        s.paste("a雪😀z");
        s.draw(&mut MockDraw::default(), SIZE, [0., 0.], 0);
        let r = field_rect(edit_layout(SIZE), 0);
        let hits = s.edit_hits.borrow().1[0].clone();
        s.click([hits[1].1, r[1] + 5.], SIZE);
        s.drag([hits[3].1, r[1] + 100.], SIZE);
        assert_eq!(s.selected_text().as_deref(), Some("雪😀"));
        s.drag([hits[0].1, r[1]], SIZE);
        assert_eq!(s.selected_text().as_deref(), Some("a"));
        s.release();
        s.drag([hits[3].1, r[1]], SIZE);
        assert_eq!(s.selected_text().as_deref(), Some("a"));
        s.paste("Q");
        let Mode::Edit { values, .. } = &s.mode else { panic!() };
        assert_eq!(values[0], "Q雪😀z");
    }

    #[test]
    fn drag_ignores_stale_layout_and_keyboard_cancels() {
        let mut s = screen(files());
        s.add_current();
        s.draw(&mut MockDraw::default(), SIZE, [0., 0.], 0);
        let r = field_rect(edit_layout(SIZE), 0);
        s.click([r[0] + 5., r[1] + 5.], SIZE);
        s.drag([r[0] + r[2], r[1]], [SIZE[0] + 1., SIZE[1]]);
        assert_eq!(s.selected_text().as_deref(), Some(""));
        s.key("key.keyboard.end", 0);
        s.drag([r[0] + 5., r[1]], SIZE);
        assert_eq!(s.selected_text().as_deref(), Some(""));
    }

    #[test]
    fn draw_modes_smoke() {
        let f = files();
        let mut s = screen(f);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Locations"));
        assert_eq!(d.clip_depth, 0);
        s.key("key.keyboard.n", 2);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [0.0, 0.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Add location"));
        s.key("key.keyboard.enter", 0);
        s.draw(&mut d, SIZE, [0., 0.], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Dimension"));
        s.key("key.keyboard.escape", 0);
        s.add_current();
        s.key("key.keyboard.enter", 2);
        s.delete_selected();
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [0.0, 0.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t.starts_with("Delete location")));
        assert!(d.texts.iter().any(|(t, _, _)| t == "Cancel"));
        assert!(d.texts.iter().any(|(t, _, _)| t == "Delete"));
    }
}
