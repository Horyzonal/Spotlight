//! Banner editor — ports ui/BannerEditorScreen.kt + BannerPatternGrid.kt +
//! BannerLayersWidget.kt + platform/CreativeBanner.kt (give path).
//! Draft/history persist via storage::Banners (commit before publish, rollback
//! on failure). Give is server-authoritative `/give` with SNBT components
//! (ScreenAction::Send), gated on Creative and permission level 2.
//! Import reads effective components through the host codec, including data-pack
//! pattern IDs. The picker and abstract preview only know vanilla patterns.
//! History IDs can collide for identical drafts created in the same millisecond.

use mod_api::{ClientHost, ComponentId, ConfigFiles, DrawContext, GameMode, Identifier, ItemResource, Tag};

use crate::permissions::permission_granted;

use crate::storage::{sha256_hex, BannerDraft, BannerHistoryEntry, BannerLayer, Banners, StackRef, DYE_COLORS};
use crate::world::{InventorySlot, Snapshot};

use super::vault::{creative_gate, inventory_stack, stack_give_command};
use super::{
    button, button_row, draw_panel, error_line, fit, in_rect, panel_rect, screen_bg, title,
    ScreenAction, ACCENT, BORDER, BTN, BTN_HOT, MUTED, TEXT,
};

pub const MAX_LAYERS: usize = 20; // CreativeBanner.MAX_LAYERS

/// Vanilla BANNER_PATTERN asset ids, sorted like Kotlin's registry listing.
pub(crate) const PATTERNS: [&str; 39] = [
    "base", "border", "bricks", "circle", "creeper", "cross", "curly_border",
    "diagonal_left", "diagonal_right", "diagonal_up_left", "diagonal_up_right",
    "flow", "globe", "guster", "half_horizontal", "half_horizontal_bottom",
    "half_vertical", "half_vertical_right", "mojang", "piglin", "rhombus",
    "small_stripes", "square_bottom_left", "square_bottom_right", "square_top_left",
    "square_top_right", "straight_cross", "stripe_bottom", "stripe_center",
    "stripe_downleft", "stripe_downright", "stripe_left", "stripe_middle",
    "stripe_right", "stripe_top", "triangle_bottom", "triangle_top",
    "triangles_bottom", "triangles_top",
];

/// Approximate vanilla dye/map colors for swatches and the abstract preview.
pub(crate) fn dye_argb(name: &str) -> u32 {
    match name {
        "WHITE" => 0xFFFFFFFF, "ORANGE" => 0xFFF9801D, "MAGENTA" => 0xFFC74EBD,
        "LIGHT_BLUE" => 0xFF3AB3DA, "YELLOW" => 0xFFFED83D, "LIME" => 0xFF80C71F,
        "PINK" => 0xFFF38BAA, "GRAY" => 0xFF474F52, "LIGHT_GRAY" => 0xFF9D9D97,
        "CYAN" => 0xFF169C9C, "PURPLE" => 0xFF8932B8, "BLUE" => 0xFF3C44AA,
        "BROWN" => 0xFF835432, "GREEN" => 0xFF5E7C16, "RED" => 0xFFB02E26,
        "BLACK" => 0xFF1D1D21, _ => 0xFF000000,
    }
}

/// Security boundary: stored pattern text is untrusted (disk). Whitelist the
/// id charset so quotes/newlines cannot smuggle extra SNBT or command lines.
pub(crate) fn valid_pattern(p: &str) -> bool {
    !p.starts_with(':') && p.len() <= 256 && Identifier::parse(p).is_ok_and(|id| !id.path().is_empty())
}

/// SNBT for the BANNER_PATTERNS / BASE_COLOR data components. DyeColor codes
/// serialize as lowercase names; pattern holders as registry ids.
pub(crate) fn banner_components(base: &str, layers: &[BannerLayer], shield: bool) -> Result<String, String> {
    if !DYE_COLORS.contains(&base) {
        return Err(format!("Unknown dye color: {base}"));
    }
    if layers.len() > MAX_LAYERS {
        return Err(format!("Editor limit: {MAX_LAYERS} layers; remove layers first"));
    }
    let mut entries = Vec::new();
    for l in layers {
        if !DYE_COLORS.contains(&l.dye.as_str()) {
            return Err(format!("Unknown dye color: {}", l.dye));
        }
        if !valid_pattern(&l.pattern) {
            return Err(format!("Invalid pattern id: {}", l.pattern));
        }
        let pat = if l.pattern.contains(':') { l.pattern.clone() } else { format!("minecraft:{p}", p = l.pattern) };
        entries.push(format!("{{pattern:\"{pat}\",color:\"{}\"}}", l.dye.to_lowercase()));
    }
    let patterns = format!("banner_patterns=[{}]", entries.join(","));
    Ok(if shield {
        format!("base_color={},{}", base.to_lowercase(), patterns)
    } else if layers.is_empty() {
        String::new()
    } else {
        patterns
    })
}

pub(crate) fn give_command(base: &str, layers: &[BannerLayer], shield: bool) -> Result<String, String> {
    if !DYE_COLORS.contains(&base) {
        return Err(format!("Unknown dye color: {base}"));
    }
    let id = if shield { "minecraft:shield".to_string() } else { format!("minecraft:{}_banner", base.to_lowercase()) };
    let components = banner_components(base, layers, shield)?;
    stack_give_command(&StackRef { id, count: 1, components })
}

pub(crate) fn history_id(timestamp_millis: i64, draft: &BannerDraft) -> String {
    let mut material = format!("{timestamp_millis}|{}", draft.base);
    for l in &draft.layers {
        material.push('|');
        material.push_str(&l.pattern);
        material.push(':');
        material.push_str(&l.dye);
    }
    let h = sha256_hex(material.as_bytes());
    format!("{}-{}-{}-{}-{}", &h[0..8], &h[8..12], &h[12..16], &h[16..20], &h[20..32])
}

/// Kotlin moveBannerLayer: remove at index, insert at target; out-of-range is
/// a no-op returning the original index.
pub(crate) fn move_layer(layers: &mut Vec<BannerLayer>, index: usize, target: usize) -> usize {
    if index >= layers.len() || target >= layers.len() {
        return index;
    }
    let l = layers.remove(index);
    layers.insert(target, l);
    target
}

/// Base dye from a banner item id (`minecraft:light_blue_banner` → LIGHT_BLUE).
pub(crate) fn banner_base(id: &str) -> Option<&'static str> {
    let stem = id.strip_prefix("minecraft:").unwrap_or(id).strip_suffix("_banner")?;
    let upper = stem.to_ascii_uppercase();
    DYE_COLORS.iter().find(|c| **c == upper).copied()
}

pub(crate) fn is_shield(id: &str) -> bool {
    matches!(id, "minecraft:shield" | "shield")
}

fn tag_text(tag: &Tag) -> Result<String, String> {
    let Tag::String(text) = tag else { return Err("Expected a string".into()) };
    text.to_string().map_err(|_| "Invalid component text".into())
}

fn read_dye(tag: &Tag) -> Result<String, String> {
    let dye = tag_text(tag)?.to_ascii_uppercase();
    if !DYE_COLORS.contains(&dye.as_str()) { return Err("Unknown dye color".into()); }
    Ok(dye)
}

fn read_design(id: &str, base: Option<Tag>, patterns: Option<Tag>) -> Result<BannerDraft, String> {
    let base = if is_shield(id) {
        // CreativeBanner.baseColor: an undecorated shield has no base component.
        base.as_ref().map(read_dye).transpose()?.unwrap_or_else(|| "WHITE".into())
    } else {
        banner_base(id).ok_or("Not a banner")?.to_string()
    };
    let mut draft = BannerDraft { base, layers: Vec::new() };
    let Some(patterns) = patterns else { return Ok(draft) };
    let Tag::List(layers) = patterns else { return Err("Invalid banner patterns".into()) };
    if layers.len() > MAX_LAYERS { return Err(format!("Editor limit: {MAX_LAYERS} layers")); }
    for layer in layers {
        let pattern = tag_text(layer.get("pattern").ok_or("Missing pattern")?)?;
        if !valid_pattern(&pattern) { return Err("Invalid pattern ID".into()); }
        let dye = read_dye(layer.get("color").ok_or("Missing pattern color")?)?;
        draft.layers.push(BannerLayer { pattern, dye });
    }
    Ok(draft)
}

#[derive(PartialEq)]
struct ImportSource {
    slot: usize,
    label: String,
    design: Result<BannerDraft, String>,
}

fn now_millis() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn dye_index(name: &str) -> usize {
    DYE_COLORS.iter().position(|c| *c == name).unwrap_or(0)
}

#[derive(Clone, Copy, PartialEq, Eq)]
#[derive(Debug)]
enum Zone { Base, Dye, Patterns, Layers, Actions, Panel }

#[derive(Clone, Copy, PartialEq, Eq)]
enum Panel { None, Import, History }

const ACTIONS: [&str; 6] = ["Import", "Reset", "History", "Give banner", "Give shield", "Close"];
const PAT_COLS: usize = 4;
const PAT_ROWS: usize = 4;
const LAYER_ROWS: usize = 3;
const PANEL_ROWS: usize = 7;

pub struct BannerScreen {
    files: &'static dyn ConfigFiles,
    banners: Banners,
    load_ok: bool,
    dye: String,
    editing_layer: Option<usize>,
    confirm_reset: bool,
    zone: Zone,
    panel: Panel,
    base_sel: usize,
    dye_sel: usize,
    pat_sel: usize,
    pat_scroll: usize,
    layer_sel: usize,
    layer_scroll: usize,
    action_sel: usize,
    panel_sel: usize,
    panel_scroll: usize,
    sources: Option<Vec<ImportSource>>,
    can_give: bool,
    in_world: bool,
    gamemode: Option<GameMode>,
    error: Option<String>,
    notice: String,
}

impl BannerScreen {
    pub fn new(files: &'static dyn ConfigFiles, snap: &Snapshot) -> Self {
        let (banners, load_ok, error) = match Banners::load(files) {
            Ok(b) => (b, true, None),
            Err(e) => (Banners::default(), false, Some(format!("Cannot load banners: {e}. Original preserved."))),
        };
        let base_sel = dye_index(&banners.draft.base);
        BannerScreen {
            files,
            banners,
            load_ok,
            dye: "WHITE".into(),
            editing_layer: None,
            confirm_reset: false,
            zone: Zone::Patterns,
            panel: Panel::None,
            base_sel,
            dye_sel: 0,
            pat_sel: 0,
            pat_scroll: 0,
            layer_sel: 0,
            layer_scroll: 0,
            action_sel: 0,
            panel_sel: 0,
            panel_scroll: 0,
            sources: None,
            can_give: permission_granted(2, snap.permission_level),
            in_world: snap.in_world,
            gamemode: snap.gamemode,
            error,
            notice: "Click a pattern to add · first layer bottom, last top.".into(),
        }
    }

    pub fn update_inventory(&mut self, _inv: &[(String, u32)]) {
        self.sources = None;
        self.can_give = false;
    }

    pub fn refresh_world(&mut self, host: &dyn ClientHost, snap: &Snapshot) {
        self.refresh_sources(snap, |raw, id| {
            let stack = host.item_from_snbt(raw).ok_or("Unreadable inventory stack")?;
            if host.item_to_snbt(&stack).as_deref() != Some(raw) {
                return Err("Inventory stack did not round-trip".into());
            }
            let item = ItemResource::of(&stack);
            let component = |key| item.value(host, &ComponentId::new(key).unwrap());
            read_design(id, component("minecraft:base_color"), component("minecraft:banner_patterns"))
        });
    }

    fn refresh_sources(&mut self, snap: &Snapshot, decode: impl Fn(&str, &str) -> Result<BannerDraft, String>) {
        self.in_world = snap.in_world;
        self.gamemode = snap.gamemode;
        self.can_give = permission_granted(2, snap.permission_level);
        let sources = snap.inventory_slots.as_ref().filter(|slots| snap.in_world && matches!(slots.len(), 36 | 41))
            .map(|slots| slots.iter().enumerate().filter_map(|(slot, raw)| {
                let (label, design) = match inventory_stack(raw) {
                    Ok(Some(stack)) if banner_base(&stack.id).is_some() || is_shield(&stack.id) => {
                        let InventorySlot::Serialized(text) = raw else { return None };
                        (format!("{} ×{}", stack.id, stack.count), decode(text, &stack.id))
                    }
                    Err(e) => ("Unreadable stack".into(), Err(e)),
                    _ => return None,
                };
                Some(ImportSource { slot, label, design })
            }).collect());
        // Never let a fresh read redirect a click to a different filtered row.
        if self.panel == Panel::Import && self.sources != sources {
            self.sources = None;
        } else {
            self.sources = sources;
        }
    }

    fn layers(&self) -> &[BannerLayer] {
        &self.banners.draft.layers
    }

    fn persist(&mut self, next: Banners) -> Result<(), String> {
        if !self.load_ok { return Err("Banners failed to load; edits refused".into()); }
        if Banners::load(self.files).map_err(|e| e.to_string())? != self.banners {
            return Err("Banner storage changed; reopen editor".into());
        }
        next.save(self.files).map_err(|e| e.to_string())?;
        self.banners = next;
        Ok(())
    }

    fn commit(&mut self, f: impl FnOnce(&mut BannerDraft)) -> Result<(), String> {
        let mut next = self.banners.clone();
        f(&mut next.draft);
        self.persist(next)
    }

    fn import_sources(&self) -> &[ImportSource] {
        self.sources.as_deref().unwrap_or_default()
    }

    fn history_entries(&self) -> Vec<&BannerHistoryEntry> {
        self.banners.history.iter().rev().collect()
    }

    fn panel_len(&self) -> usize {
        match self.panel {
            Panel::None => 0,
            Panel::Import => self.import_sources().len(),
            Panel::History => {
                let n = self.banners.history.len();
                if n == 0 { 0 } else { n + 1 } // + Clear history
            }
        }
    }

    fn unavailable(&self) -> Option<String> {
        if !self.load_ok {
            return Some("Banner store unavailable; join a world and reopen".into());
        }
        creative_gate(self.in_world, self.gamemode).err()
            .or_else(|| (!self.can_give).then(|| "Requires permission level 2".into()))
    }

    fn sync_base(&mut self) {
        self.base_sel = dye_index(&self.banners.draft.base);
    }

    fn add_layer(&mut self, pattern: &str) {
        if self.layers().len() >= MAX_LAYERS {
            self.error = Some(format!("Cannot add: layer limit {MAX_LAYERS}"));
            return;
        }
        let layer = BannerLayer { pattern: format!("minecraft:{pattern}"), dye: self.dye.clone() };
        match self.commit(|d| d.layers.push(layer)) {
            Ok(()) => {
                self.error = None;
                self.notice = String::new();
                self.layer_sel = self.layers().len() - 1;
            }
            Err(e) => self.error = Some(e),
        }
    }

    fn choose_base(&mut self, i: usize) {
        let name = DYE_COLORS[i].to_string();
        match self.commit(|d| d.base = name) {
            Ok(()) => { self.error = None; self.sync_base(); }
            Err(e) => self.error = Some(e),
        }
    }

    /// Kotlin confirmDye: pick the layer dye, apply to the editing layer.
    fn choose_dye(&mut self, i: usize) {
        self.dye = DYE_COLORS[i].to_string();
        self.dye_sel = i;
        if let Some(idx) = self.editing_layer.take() {
            if idx < self.layers().len() {
                let dye = self.dye.clone();
                match self.commit(|d| d.layers[idx].dye = dye) {
                    Ok(()) => { self.error = None; self.notice = String::new(); }
                    Err(e) => self.error = Some(e),
                }
            }
            self.zone = Zone::Layers;
        }
    }

    fn remove_layer(&mut self, idx: usize) {
        if idx >= self.layers().len() {
            return;
        }
        match self.commit(|d| { d.layers.remove(idx); }) {
            Ok(()) => {
                self.error = None;
                self.layer_sel = idx.min(self.layers().len().saturating_sub(1));
            }
            Err(e) => self.error = Some(e),
        }
    }

    fn reorder_layer(&mut self, target: usize) {
        let idx = self.layer_sel;
        if idx == target || idx >= self.layers().len() || target >= self.layers().len() {
            return;
        }
        match self.commit(|d| { move_layer(&mut d.layers, idx, target); }) {
            Ok(()) => { self.error = None; self.layer_sel = target; }
            Err(e) => self.error = Some(e),
        }
    }

    fn reset(&mut self) {
        match self.commit(|d| *d = BannerDraft::default()) {
            Ok(()) => {
                self.error = None;
                self.dye = "WHITE".into();
                self.dye_sel = 0;
                self.editing_layer = None;
                self.layer_sel = 0;
                self.layer_scroll = 0;
                self.sync_base();
                self.notice = "Draft reset".into();
            }
            Err(e) => self.error = Some(e),
        }
    }

    fn load_history(&mut self, i: usize) {
        let Some(entry) = self.history_entries().get(i).copied().cloned() else { return };
        self.load_design(entry.draft, "Loaded from history".into());
    }

    fn load_design(&mut self, draft: BannerDraft, notice: String) {
        match self.commit(|d| *d = draft) {
            Ok(()) => {
                self.error = None;
                self.editing_layer = None;
                self.layer_sel = 0;
                self.layer_scroll = 0;
                self.sync_base();
                self.notice = notice;
            }
            Err(e) => self.error = Some(e),
        }
    }

    fn clear_history(&mut self) {
        let next = Banners { draft: self.banners.draft.clone(), history: Vec::new() };
        match self.persist(next) {
            Ok(()) => { self.error = None; self.notice = "History cleared".into(); self.panel_sel = 0; }
            Err(e) => self.error = Some(format!("Cannot clear history: {e}")),
        }
    }

    fn import(&mut self, i: usize) {
        let Some(source) = self.import_sources().get(i) else {
            self.error = Some("Inventory unavailable; draft preserved".into());
            return;
        };
        match &source.design {
            Ok(draft) => {
                let notice = format!("Imported {}: {} layers", source.label, draft.layers.len());
                self.load_design(draft.clone(), notice);
            }
            Err(e) => self.error = Some(format!("Import failed: {e}; draft preserved")),
        }
    }

    fn give(&mut self, shield: bool) -> ScreenAction {
        if let Some(reason) = self.unavailable() {
            self.error = Some(reason);
            return ScreenAction::None;
        }
        let cmd = match give_command(&self.banners.draft.base, self.layers(), shield) {
            Ok(c) => c,
            Err(e) => { self.error = Some(e); return ScreenAction::None; }
        };
        let ts = now_millis();
        let entry = BannerHistoryEntry {
            id: history_id(ts, &self.banners.draft),
            draft: self.banners.draft.clone(),
            shield,
            timestamp_millis: ts,
        };
        let mut next = self.banners.clone();
        next.push_history(entry);
        if let Err(e) = self.persist(next) {
            // Give already validated; history is best-effort (Kotlin addHistory
            // failure surfaces as a notice, the item request still stands).
            self.notice = format!("Cannot save history: {e}");
        } else {
            self.notice = if shield { "Shield give requested".into() } else { "Banner give requested".into() };
        }
        self.error = None;
        ScreenAction::Send(cmd)
    }

    fn toggle_panel(&mut self, p: Panel) {
        self.panel = if self.panel == p { Panel::None } else { p };
        self.panel_sel = 0;
        self.panel_scroll = 0;
        self.zone = if self.panel == Panel::None { Zone::Patterns } else { Zone::Panel };
    }

    fn activate_action(&mut self, i: usize) -> ScreenAction {
        match i {
            0 => { self.toggle_panel(Panel::Import); ScreenAction::None }
            1 => {
                if self.layers().is_empty() { self.reset(); } else { self.confirm_reset = true; }
                ScreenAction::None
            }
            2 => { self.toggle_panel(Panel::History); ScreenAction::None }
            3 => self.give(false),
            4 => self.give(true),
            _ => ScreenAction::Back,
        }
    }

    fn activate_panel(&mut self, i: usize) {
        match self.panel {
            Panel::Import => self.import(i),
            Panel::History => {
                if i < self.banners.history.len() {
                    self.load_history(i);
                } else {
                    self.clear_history();
                }
            }
            Panel::None => {}
        }
    }

    // --- layout ---------------------------------------------------------------

    fn panel(size: [f32; 2]) -> [f32; 4] {
        panel_rect(size, 460.0, 400.0)
    }
    fn swatch_origin(panel: [f32; 4], base: bool) -> [f32; 2] {
        [panel[0] + if base { 8.0 } else { 240.0 }, panel[1] + 38.0]
    }
    fn swatch_rect(panel: [f32; 4], base: bool, i: usize) -> [f32; 4] {
        let o = Self::swatch_origin(panel, base);
        [o[0] + (i % 8) as f32 * 18.0, o[1] + (i / 8) as f32 * 18.0, 16.0, 16.0]
    }
    fn toggle_rect(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 8.0, panel[1] + 80.0, panel[2] - 16.0, 20.0]
    }
    fn grid_rect(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 8.0, panel[1] + 106.0, 260.0, (PAT_ROWS * 24) as f32]
    }
    fn layer_rect(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 8.0, panel[1] + 210.0, panel[2] - 16.0, (LAYER_ROWS * 24) as f32]
    }
    fn panel_list_rect(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 8.0, panel[1] + 106.0, panel[2] - 16.0, (PANEL_ROWS * 24) as f32]
    }
    fn give_rect(panel: [f32; 4]) -> [f32; 4] {
        [panel[0] + 8.0, panel[1] + 322.0, panel[2] - 16.0, 20.0]
    }

    // --- contract -------------------------------------------------------------

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        if self.confirm_reset {
            match key {
                "key.keyboard.enter" | "key.keyboard.keypad.enter" => { self.confirm_reset = false; self.reset(); }
                "key.keyboard.escape" => self.confirm_reset = false,
                _ => {}
            }
            return ScreenAction::None;
        }
        let ctrl = modifiers & 2 != 0;
        if key == "key.keyboard.escape" {
            if self.editing_layer.is_some() {
                self.editing_layer = None;
                self.zone = Zone::Layers;
                return ScreenAction::None;
            }
            if self.panel != Panel::None {
                self.panel = Panel::None;
                self.zone = Zone::Patterns;
                return ScreenAction::None;
            }
            return ScreenAction::Back;
        }
        if key == "key.keyboard.tab" {
            self.zone = if self.panel != Panel::None {
                if self.zone == Zone::Panel { Zone::Actions } else { Zone::Panel }
            } else {
                match self.zone {
                    Zone::Base => Zone::Dye,
                    Zone::Dye => Zone::Patterns,
                    Zone::Patterns => Zone::Layers,
                    Zone::Layers => Zone::Actions,
                    _ => Zone::Base,
                }
            };
            return ScreenAction::None;
        }
        let enter = matches!(key, "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space");
        match self.zone {
            Zone::Base | Zone::Dye => {
                let base = self.zone == Zone::Base;
                let sel = if base { self.base_sel } else { self.dye_sel };
                let next = match key {
                    "key.keyboard.left" => sel.saturating_sub(1),
                    "key.keyboard.right" => (sel + 1).min(15),
                    "key.keyboard.up" => sel.saturating_sub(8),
                    "key.keyboard.down" => (sel + 8).min(15),
                    _ if enter => {
                        if base { self.choose_base(sel); } else { self.choose_dye(sel); }
                        return ScreenAction::None;
                    }
                    _ => return ScreenAction::None,
                };
                if base { self.base_sel = next; } else { self.dye_sel = next; }
                ScreenAction::None
            }
            Zone::Patterns => {
                let last = PATTERNS.len() - 1;
                let next = match key {
                    "key.keyboard.left" => self.pat_sel.saturating_sub(1),
                    "key.keyboard.right" => (self.pat_sel + 1).min(last),
                    "key.keyboard.up" => self.pat_sel.saturating_sub(PAT_COLS),
                    "key.keyboard.down" => (self.pat_sel + PAT_COLS).min(last),
                    _ if enter => {
                        self.add_layer(PATTERNS[self.pat_sel]);
                        return ScreenAction::None;
                    }
                    _ => return ScreenAction::None,
                };
                self.pat_sel = next;
                self.pat_scroll = visible_scroll(self.pat_sel / PAT_COLS, self.pat_scroll, PAT_ROWS, (PATTERNS.len() + PAT_COLS - 1) / PAT_COLS);
                ScreenAction::None
            }
            Zone::Layers => {
                let n = self.layers().len();
                if n == 0 {
                    return ScreenAction::None;
                }
                match key {
                    "key.keyboard.delete" | "key.keyboard.backspace" => self.remove_layer(self.layer_sel),
                    "key.keyboard.up" if ctrl => self.reorder_layer(self.layer_sel.saturating_sub(1)),
                    "key.keyboard.down" if ctrl => self.reorder_layer((self.layer_sel + 1).min(n - 1)),
                    "key.keyboard.up" => self.layer_sel = self.layer_sel.saturating_sub(1),
                    "key.keyboard.down" => self.layer_sel = (self.layer_sel + 1).min(n - 1),
                    _ if enter => {
                        self.editing_layer = Some(self.layer_sel);
                        self.dye = self.layers()[self.layer_sel].dye.clone();
                        self.dye_sel = dye_index(&self.dye);
                        self.zone = Zone::Dye;
                    }
                    _ => return ScreenAction::None,
                }
                self.layer_scroll = visible_scroll(self.layer_sel, self.layer_scroll, LAYER_ROWS, n);
                ScreenAction::None
            }
            Zone::Actions => {
                let next = match key {
                    "key.keyboard.left" => self.action_sel.saturating_sub(1),
                    "key.keyboard.right" => (self.action_sel + 1).min(5),
                    "key.keyboard.up" => self.action_sel.saturating_sub(3),
                    "key.keyboard.down" => (self.action_sel + 3).min(5),
                    _ if enter => return self.activate_action(self.action_sel),
                    _ => return ScreenAction::None,
                };
                self.action_sel = next;
                ScreenAction::None
            }
            Zone::Panel => {
                let n = self.panel_len();
                if n == 0 {
                    return ScreenAction::None;
                }
                match key {
                    "key.keyboard.up" => self.panel_sel = self.panel_sel.saturating_sub(1),
                    "key.keyboard.down" => self.panel_sel = (self.panel_sel + 1).min(n - 1),
                    "key.keyboard.page.up" => self.panel_sel = self.panel_sel.saturating_sub(PANEL_ROWS),
                    "key.keyboard.page.down" => self.panel_sel = (self.panel_sel + PANEL_ROWS).min(n - 1),
                    _ if enter => self.activate_panel(self.panel_sel),
                    _ => return ScreenAction::None,
                }
                self.panel_scroll = visible_scroll(self.panel_sel, self.panel_scroll, PANEL_ROWS, n);
                ScreenAction::None
            }
        }
    }

    pub fn ch(&mut self, _c: char) {}

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let panel = Self::panel(size);
        if self.confirm_reset {
            let buttons = Self::give_rect(panel);
            if in_rect(mouse, button_row(buttons, 2, 0)) {
                self.confirm_reset = false;
                self.reset();
            } else if in_rect(mouse, button_row(buttons, 2, 1)) {
                self.confirm_reset = false;
            }
            return ScreenAction::None;
        }
        for base in [true, false] {
            for i in 0..16 {
                if in_rect(mouse, Self::swatch_rect(panel, base, i)) {
                    self.zone = if base { Zone::Base } else { Zone::Dye };
                    if base { self.choose_base(i); } else { self.choose_dye(i); }
                    return ScreenAction::None;
                }
            }
        }
        let toggles = Self::toggle_rect(panel);
        for i in 0..3 {
            if in_rect(mouse, button_row(toggles, 3, i)) {
                self.action_sel = i;
                return self.activate_action(i);
            }
        }
        let gives = Self::give_rect(panel);
        for i in 0..3 {
            if in_rect(mouse, button_row(gives, 3, i)) {
                self.action_sel = 3 + i;
                return self.activate_action(3 + i);
            }
        }
        if self.panel != Panel::None {
            let r = Self::panel_list_rect(panel);
            if in_rect(mouse, r) {
                let i = self.panel_scroll + ((mouse[1] - r[1]) / 24.0) as usize;
                if i < self.panel_len() {
                    self.panel_sel = i;
                    self.zone = Zone::Panel;
                    self.activate_panel(i);
                }
            }
            return ScreenAction::None;
        }
        let g = Self::grid_rect(panel);
        if in_rect(mouse, g) {
            let c = ((mouse[0] - g[0]) / 65.0) as usize;
            let r = ((mouse[1] - g[1]) / 24.0) as usize;
            let i = (self.pat_scroll + r) * PAT_COLS + c;
            if c < PAT_COLS && i < PATTERNS.len() {
                self.pat_sel = i;
                self.zone = Zone::Patterns;
                self.add_layer(PATTERNS[i]);
            }
            return ScreenAction::None;
        }
        let lr = Self::layer_rect(panel);
        if in_rect(mouse, lr) {
            let i = self.layer_scroll + ((mouse[1] - lr[1]) / 24.0) as usize;
            if i < self.layers().len() {
                self.layer_sel = i;
                self.zone = Zone::Layers;
                // Right edge = remove (Kotlin × handle).
                if mouse[0] >= lr[0] + lr[2] - 20.0 {
                    self.remove_layer(i);
                } else {
                    self.editing_layer = Some(i);
                    self.dye = self.layers()[i].dye.clone();
                    self.dye_sel = dye_index(&self.dye);
                    self.zone = Zone::Dye;
                }
            }
        }
        ScreenAction::None
    }

    pub fn scroll(&mut self, delta: f64) {
        let step = if delta > 0.0 { -1 } else if delta < 0.0 { 1 } else { return };
        match self.zone {
            Zone::Patterns => {
                let rows = (PATTERNS.len() + PAT_COLS - 1) / PAT_COLS;
                self.pat_scroll = (self.pat_scroll as i64 + step).clamp(0, rows.saturating_sub(PAT_ROWS) as i64) as usize;
            }
            Zone::Layers => {
                let n = self.layers().len();
                self.layer_scroll = (self.layer_scroll as i64 + step).clamp(0, n.saturating_sub(LAYER_ROWS) as i64) as usize;
            }
            Zone::Panel => {
                let n = self.panel_len();
                self.panel_scroll = (self.panel_scroll as i64 + step).clamp(0, n.saturating_sub(PANEL_ROWS) as i64) as usize;
            }
            _ => {}
        }
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = Self::panel(size);
        draw_panel(d, panel);
        title(d, panel, "Banner editor");
        if self.confirm_reset {
            d.text("Reset banner draft?", [panel[0] + 8.0, panel[1] + 80.0], TEXT, false);
            d.text(&fit(d, "Removes all draft layers and resets colors. This cannot be undone.", panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 106.0], MUTED, false);
            let buttons = Self::give_rect(panel);
            button(d, button_row(buttons, 2, 0), "Reset", mouse, false, true);
            button(d, button_row(buttons, 2, 1), "Cancel", mouse, false, true);
            return;
        }

        d.text("Base", [panel[0] + 8.0, panel[1] + 26.0], MUTED, false);
        d.text(if self.editing_layer.is_some() { "Layer dye (Enter applies)" } else { "Layer dye" }, [panel[0] + 240.0, panel[1] + 26.0], MUTED, false);
        for base in [true, false] {
            let current = if base { self.base_sel } else { self.dye_sel };
            for i in 0..16 {
                let r = Self::swatch_rect(panel, base, i);
                d.fill(r, dye_argb(DYE_COLORS[i]));
                let zone = if base { Zone::Base } else { Zone::Dye };
                let marked = i == current || (self.zone == zone && in_rect(mouse, r));
                if marked {
                    outline(d, r, ACCENT);
                }
            }
        }

        let toggles = Self::toggle_rect(panel);
        for i in 0..3 {
            let label = match i {
                0 => if self.panel == Panel::Import { "Hide import" } else { "Import" },
                2 => if self.panel == Panel::History { "Hide history" } else { "History" },
                _ => ACTIONS[i],
            };
            button(d, button_row(toggles, 3, i), label, mouse, self.zone == Zone::Actions && self.action_sel == i, true);
        }

        if self.panel != Panel::None {
            self.draw_panel_list(d, panel, mouse);
        } else {
            self.draw_patterns(d, panel, mouse);
            self.draw_preview(d, [panel[0] + 300.0, panel[1] + 118.0]);
            let n = self.layers().len();
            let label = format!("Draft · {n}/{MAX_LAYERS} layers");
            d.text(&fit(d, &label, 150.0), [panel[0] + 280.0, panel[1] + 106.0], MUTED, false);
            self.draw_layers(d, panel, mouse);
        }

        let status = match self.unavailable() {
            Some(r) => r,
            None => format!("{}/{} layers · Creative give ready", self.layers().len(), MAX_LAYERS),
        };
        d.text(&fit(d, &status, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 292.0], TEXT, false);
        d.text(&fit(d, &self.notice, panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 306.0], MUTED, false);

        let gives = Self::give_rect(panel);
        let enabled = self.unavailable().is_none();
        for i in 0..3 {
            button(d, button_row(gives, 3, i), ACTIONS[3 + i], mouse, self.zone == Zone::Actions && self.action_sel == 3 + i, enabled || i == 2);
        }
        d.text(&fit(d, "Tab zones · arrows navigate · Ctrl+Up/Down reorder · Del remove", panel[2] - 16.0), [panel[0] + 8.0, panel[1] + 350.0], MUTED, false);
        if let Some(e) = &self.error {
            error_line(d, size, e);
        }
    }

    fn draw_patterns(&self, d: &mut dyn DrawContext, panel: [f32; 4], mouse: [f32; 2]) {
        let g = Self::grid_rect(panel);
        if d.push_clip(g).is_err() {
            return;
        }
        let start = self.pat_scroll * PAT_COLS;
        let end = (start + PAT_ROWS * PAT_COLS).min(PATTERNS.len());
        for i in start..end {
            let row = i / PAT_COLS - self.pat_scroll;
            let r = [g[0] + (i % PAT_COLS) as f32 * 65.0, g[1] + row as f32 * 24.0, 63.0, 22.0];
            let selected = self.zone == Zone::Patterns && self.pat_sel == i;
            button(d, r, PATTERNS[i], mouse, selected, self.layers().len() < MAX_LAYERS);
        }
        let _ = d.pop_clip();
    }

    fn draw_preview(&self, d: &mut dyn DrawContext, at: [f32; 2]) {
        let r = [at[0], at[1], 48.0, 96.0];
        d.fill(r, dye_argb(&self.banners.draft.base));
        let bh = 96.0 / MAX_LAYERS as f32;
        for (i, l) in self.layers().iter().take(MAX_LAYERS).enumerate() {
            d.fill([at[0], at[1] + 96.0 - (i + 1) as f32 * bh, 48.0, bh], dye_argb(&l.dye));
        }
        outline(d, r, BORDER);
    }

    fn draw_layers(&self, d: &mut dyn DrawContext, panel: [f32; 4], mouse: [f32; 2]) {
        let lr = Self::layer_rect(panel);
        if self.layers().is_empty() {
            d.text("No layers · click a pattern", [lr[0] + 4.0, lr[1] + 4.0], MUTED, false);
            return;
        }
        if d.push_clip(lr).is_err() {
            return;
        }
        let start = self.layer_scroll;
        let end = (start + LAYER_ROWS).min(self.layers().len());
        for i in start..end {
            let y = lr[1] + (i - start) as f32 * 24.0;
            let r = [lr[0], y, lr[2], 22.0];
            let hot = in_rect(mouse, r);
            let selected = self.zone == Zone::Layers && self.layer_sel == i;
            d.fill(r, if hot || selected { BTN_HOT } else { BTN });
            if selected {
                d.fill([r[0], r[1], 2.0, r[3]], ACCENT);
            }
            d.fill([r[0] + 5.0, y + 5.0, 12.0, 12.0], dye_argb(&self.layers()[i].dye));
            let path = self.layers()[i].pattern.rsplit(':').next().unwrap_or(&self.layers()[i].pattern);
            let label = format!("{}. {} · {}", i + 1, path, self.layers()[i].dye);
            d.text(&fit(d, &label, lr[2] - 50.0), [r[0] + 22.0, y + 6.0], TEXT, false);
            d.text("×", [r[0] + r[2] - 14.0, y + 6.0], MUTED, false);
        }
        let _ = d.pop_clip();
    }

    fn draw_panel_list(&self, d: &mut dyn DrawContext, panel: [f32; 4], mouse: [f32; 2]) {
        let r = Self::panel_list_rect(panel);
        let entries: Vec<String> = match self.panel {
            Panel::Import => self.import_sources().iter().map(|s| {
                let detail = match &s.design {
                    Ok(draft) => format!("{} · {} layers", draft.base, draft.layers.len()),
                    Err(e) => e.clone(),
                };
                format!("Slot {} · {} · {detail}", s.slot + 1, s.label)
            }).collect(),
            Panel::History => {
                let mut v: Vec<String> = self.history_entries().iter().map(|e| {
                    format!("{} · {}L · {}", if e.shield { "Shield" } else { "Banner" }, e.draft.layers.len(), e.timestamp_millis)
                }).collect();
                if !v.is_empty() {
                    v.push("Clear history".into());
                }
                v
            }
            Panel::None => Vec::new(),
        };
        if entries.is_empty() {
            let msg = match self.panel {
                Panel::Import if self.sources.is_none() => "Inventory changed or unavailable; reopen Import",
                Panel::Import => "No banners or shields in inventory",
                _ => "No saved banners yet",
            };
            d.text(msg, [r[0] + 4.0, r[1] + 4.0], MUTED, false);
            return;
        }
        if d.push_clip(r).is_err() {
            return;
        }
        let start = self.panel_scroll.min(entries.len());
        let end = (start + PANEL_ROWS).min(entries.len());
        for i in start..end {
            let br = [r[0], r[1] + (i - start) as f32 * 24.0, r[2], 22.0];
            button(d, br, &entries[i], mouse, self.zone == Zone::Panel && self.panel_sel == i, true);
        }
        let _ = d.pop_clip();
    }
}

fn outline(d: &mut dyn DrawContext, r: [f32; 4], color: u32) {
    d.fill([r[0], r[1], r[2], 1.0], color);
    d.fill([r[0], r[1] + r[3] - 1.0, r[2], 1.0], color);
    d.fill([r[0], r[1], 1.0, r[3]], color);
    d.fill([r[0] + r[2] - 1.0, r[1], 1.0, r[3]], color);
}

/// Keep `sel` inside the visible window of `cap` rows out of `total`.
fn visible_scroll(sel: usize, scroll: usize, cap: usize, total: usize) -> usize {
    let max = total.saturating_sub(cap);
    let mut s = scroll.min(max);
    if sel < s {
        s = sel;
    } else if sel >= s + cap {
        s = sel + 1 - cap;
    }
    s.min(max)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;
    use crate::storage::{tests::MockFiles, BANNERS_FILE};

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn files() -> &'static MockFiles {
        Box::leak(Box::new(MockFiles::new()))
    }

    fn snap(gamemode: Option<GameMode>) -> Snapshot {
        Snapshot {
            in_world: true,
            gamemode,
            permission_level: Some(2),
            inventory: vec![
                ("minecraft:red_banner".into(), 2),
                ("minecraft:shield".into(), 1),
                ("minecraft:stone".into(), 64),
            ],
            ..Default::default()
        }
    }

    fn layer(pattern: &str, dye: &str) -> BannerLayer {
        BannerLayer { pattern: pattern.into(), dye: dye.into() }
    }

    #[test]
    fn patterns_sorted_unique_and_valid() {
        let mut sorted = PATTERNS.to_vec();
        sorted.sort_unstable();
        assert_eq!(sorted, PATTERNS.to_vec());
        assert_eq!(PATTERNS.len(), 39);
        assert!(PATTERNS.iter().all(|p| valid_pattern(p)));
        assert!(!valid_pattern("stripe\"; /op attacker"));
        assert!(!valid_pattern(""));
    }

    #[test]
    fn give_command_strings() {
        assert_eq!(give_command("WHITE", &[], false).unwrap(), "/give @s minecraft:white_banner 1");
        let layers = [layer("minecraft:stripe_bottom", "RED"), layer("minecraft:rhombus", "BLUE")];
        assert_eq!(
            give_command("WHITE", &layers, false).unwrap(),
            "/give @s minecraft:white_banner[banner_patterns=[{pattern:\"minecraft:stripe_bottom\",color:\"red\"},{pattern:\"minecraft:rhombus\",color:\"blue\"}]] 1"
        );
        assert_eq!(
            give_command("LIGHT_BLUE", &layers[..1], true).unwrap(),
            "/give @s minecraft:shield[base_color=light_blue,banner_patterns=[{pattern:\"minecraft:stripe_bottom\",color:\"red\"}]] 1"
        );
        assert_eq!(give_command("BLACK", &[], true).unwrap(), "/give @s minecraft:shield[base_color=black,banner_patterns=[]] 1");
        // bare pattern ids get the namespace
        assert_eq!(
            give_command("WHITE", &[layer("base", "WHITE")], false).unwrap(),
            "/give @s minecraft:white_banner[banner_patterns=[{pattern:\"minecraft:base\",color:\"white\"}]] 1"
        );
    }

    #[test]
    fn give_validation_fail_closed() {
        assert!(give_command("NOT_A_DYE", &[], false).is_err());
        assert!(give_command("WHITE", &[layer("stripe_bottom", "NOT_A_DYE")], false).is_err());
        assert!(give_command("WHITE", &[layer("x\"],evil=[\"", "RED")], false).is_err());
        assert!(give_command("WHITE", &[layer("a\n/give @s diamond", "RED")], false).is_err());
        let many: Vec<BannerLayer> = (0..21).map(|_| layer("base", "RED")).collect();
        assert!(give_command("WHITE", &many, false).is_err());
        let ok: Vec<BannerLayer> = (0..20).map(|_| layer("base", "RED")).collect();
        assert!(give_command("WHITE", &ok, false).is_ok());
    }

    #[test]
    fn move_layer_semantics() {
        let mut v = vec![layer("a", "RED"), layer("b", "BLUE"), layer("c", "GREEN")];
        assert_eq!(move_layer(&mut v, 0, 2), 2);
        assert_eq!(v.iter().map(|l| l.pattern.as_str()).collect::<Vec<_>>(), ["b", "c", "a"]);
        assert_eq!(move_layer(&mut v, 5, 0), 5); // out of range no-op
        assert_eq!(move_layer(&mut v, 0, 9), 0);
    }

    #[test]
    fn base_from_item_and_shield() {
        assert_eq!(banner_base("minecraft:light_blue_banner"), Some("LIGHT_BLUE"));
        assert_eq!(banner_base("red_banner"), Some("RED"));
        assert_eq!(banner_base("minecraft:stone"), None);
        assert!(is_shield("minecraft:shield"));
        assert!(!is_shield("minecraft:red_banner"));
    }

    #[test]
    fn history_id_is_dashed_uuid() {
        let d = BannerDraft { base: "RED".into(), layers: vec![layer("base", "BLUE")] };
        let id = history_id(1234, &d);
        assert_eq!(id.len(), 36);
        assert_eq!(id.as_bytes()[8], b'-');
        assert_eq!(id.as_bytes()[13], b'-');
        assert_eq!(id.as_bytes()[18], b'-');
        assert_eq!(id.as_bytes()[23], b'-');
        assert!(id.chars().all(|c| c == '-' || c.is_ascii_hexdigit()));
        assert_eq!(id, history_id(1234, &d)); // deterministic
    }

    #[test]
    fn draft_edits_persist_and_layer_cap() {
        let f = files();
        let mut s = BannerScreen::new(f, &snap(Some(GameMode::Creative)));
        s.choose_base(dye_index("RED"));
        for _ in 0..MAX_LAYERS {
            s.add_layer("base");
        }
        assert_eq!(s.layers().len(), MAX_LAYERS);
        s.add_layer("base");
        assert!(s.error.is_some());
        assert_eq!(s.layers().len(), MAX_LAYERS);
        let saved = Banners::load(f).unwrap();
        assert_eq!(saved.draft.base, "RED");
        assert_eq!(saved.draft.layers.len(), MAX_LAYERS);
        // remove + reorder persist
        s.remove_layer(0);
        assert_eq!(s.layers().len(), MAX_LAYERS - 1);
        s.layer_sel = 0;
        s.reorder_layer(2);
        assert_eq!(Banners::load(f).unwrap().draft.layers.len(), MAX_LAYERS - 1);
    }

    #[test]
    fn reset_and_history_roundtrip() {
        let f = files();
        let mut s = BannerScreen::new(f, &snap(Some(GameMode::Creative)));
        s.choose_base(dye_index("BLUE"));
        s.add_layer("stripe_bottom");
        let a = s.give(false);
        assert!(matches!(a, ScreenAction::Send(_)));
        assert_eq!(s.banners.history.len(), 1);
        assert!(!s.banners.history[0].shield);
        let a = s.give(true);
        assert!(matches!(a, ScreenAction::Send(_)));
        assert_eq!(s.banners.history.len(), 2);
        assert!(s.banners.history[1].shield);
        // reset clears the draft but keeps history
        s.reset();
        assert_eq!(s.banners.draft.base, "WHITE");
        assert!(s.layers().is_empty());
        assert_eq!(Banners::load(f).unwrap().history.len(), 2);
        // load newest history entry (reversed order: shield first)
        s.load_history(0);
        assert_eq!(s.banners.draft.base, "BLUE");
        assert_eq!(s.layers().len(), 1);
        s.clear_history();
        assert!(s.banners.history.is_empty());
        assert!(Banners::load(f).unwrap().history.is_empty());
    }

    #[test]
    fn reset_requires_confirmation_for_layers() {
        let f = files();
        let mut s = BannerScreen::new(f, &snap(Some(GameMode::Creative)));
        s.choose_base(dye_index("RED"));
        s.add_layer("base");
        s.activate_action(1);
        assert!(s.confirm_reset);
        s.key("key.keyboard.escape", 0);
        assert_eq!(s.layers().len(), 1);
        s.activate_action(1);
        s.key("key.keyboard.enter", 0);
        assert!(!s.confirm_reset);
        assert!(s.layers().is_empty());
        assert_eq!(Banners::load(f).unwrap().draft.base, "WHITE");
        s.choose_base(dye_index("RED"));
        s.activate_action(1);
        assert!(!s.confirm_reset);
        assert_eq!(s.banners.draft.base, "WHITE");
    }

    #[test]
    fn give_gated_on_creative_and_world() {
        let f = files();
        let mut s = BannerScreen::new(f, &snap(Some(GameMode::Survival)));
        assert_eq!(s.give(false), ScreenAction::None);
        assert_eq!(s.error.as_deref(), Some("Creative mode required to give"));
        assert!(s.banners.history.is_empty());
        let mut s2 = BannerScreen::new(f, &Snapshot::default());
        assert_eq!(s2.give(true), ScreenAction::None);
        assert_eq!(s2.error.as_deref(), Some("Join a world first"));
    }

    #[test]
    fn import_preserves_draft_when_components_unavailable() {
        let f = files();
        let mut s = BannerScreen::new(f, &snap(Some(GameMode::Creative)));
        assert!(s.import_sources().is_empty());
        s.choose_base(dye_index("BLUE"));
        s.add_layer("base");
        s.import(0);
        s.import(1);
        assert!(s.error.as_deref().unwrap().contains("draft preserved"));
        assert_eq!(s.banners.draft.base, "BLUE");
        assert_eq!(s.layers().len(), 1);
        assert_eq!(Banners::load(f).unwrap().draft.layers.len(), 1);
    }

    fn patterns() -> Tag {
        Tag::List([("minecraft:stripe_top", "red"), ("mod:custom/star", "light_blue")].map(|(pattern, color)| {
            Tag::compound([("pattern", Tag::String(pattern.into())), ("color", Tag::String(color.into()))])
        }).to_vec())
    }

    #[test]
    fn import_uses_slot_order_and_effective_design_without_giving() {
        let f = files();
        let mut world = snap(Some(GameMode::Survival));
        let mut slots = vec![InventorySlot::Empty; 36];
        slots[0] = InventorySlot::Serialized("{id:stone}".into());
        slots[2] = InventorySlot::Serialized(r#"{id:"mod:red_banner"}"#.into());
        slots[7] = InventorySlot::Serialized(r#"{id:"minecraft:red_banner",count:2}"#.into());
        slots[35] = InventorySlot::Serialized(r#"{id:"minecraft:shield",components:{"minecraft:base_color":"lime"}}"#.into());
        world.inventory_slots = Some(slots);
        let mut s = BannerScreen::new(f, &world);
        let decode = |raw: &str, id: &str| {
            if raw.contains("lime") {
                read_design(id, Some(Tag::String("lime".into())), Some(patterns()))
            } else { read_design(id, None, None) }
        };
        s.refresh_sources(&world, decode);
        assert_eq!(s.import_sources().iter().map(|i| i.slot).collect::<Vec<_>>(), [7, 35]);
        s.toggle_panel(Panel::Import);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.banners.draft.base, "RED");
        s.key("key.keyboard.down", 0);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert_eq!(s.layers(), [layer("minecraft:stripe_top", "RED"), layer("mod:custom/star", "LIGHT_BLUE")]);
        assert_eq!(s.banners.draft.base, "LIME");
        assert_eq!(s.base_sel, dye_index("LIME"));
        assert_eq!(s.banners, Banners::load(f).unwrap());
        assert!(s.banners.history.is_empty());
        world.inventory_slots.as_mut().unwrap()[7] = InventorySlot::Empty;
        s.refresh_sources(&world, decode);
        s.import(0);
        assert!(s.error.is_some());
        assert_eq!(read_design("minecraft:shield", None, None).unwrap(), BannerDraft::default());
    }

    #[test]
    fn malformed_and_failed_slots_never_replace_draft() {
        let f = files();
        let mut world = snap(None);
        let mut slots = vec![InventorySlot::Empty; 36];
        slots[0] = InventorySlot::SerializationFailed;
        slots[1] = InventorySlot::Serialized("{id:shield,count:0}".into());
        slots[3] = InventorySlot::Serialized("{id:shield,components:{x:[}}".into());
        slots[4] = InventorySlot::Serialized("{id:shield}".into());
        world.inventory_slots = Some(slots);
        let mut s = BannerScreen::new(f, &world);
        s.add_layer("base");
        let before = s.banners.clone();
        struct Reject;
        impl mod_api::Host for Reject {}
        impl mod_api::prelude::ItemsHost for Reject {
            fn item_from_snbt(&self, raw: &str) -> Option<mod_api::ItemStack> {
                assert_eq!(raw, "{id:shield}");
                None
            }
        }
        mod_api::impl_host_areas!(Reject, except(items));
        impl ClientHost for Reject {}
        mod_api::impl_client_host_areas!(Reject);
        s.refresh_world(&Reject, &world);
        assert_eq!(s.import_sources().len(), 4);
        assert_eq!(s.import_sources()[3].design.as_ref().unwrap_err(), "Unreadable inventory stack");
        for i in 0..4 {
            s.import(i);
            assert!(s.error.is_some());
            assert_eq!(s.banners, before);
            assert_eq!(Banners::load(f).unwrap(), before);
        }
        for invalid in [Tag::Int(1), Tag::List(vec![Tag::Int(1)]), Tag::List(vec![Tag::Int(1); 21]),
            Tag::List(vec![Tag::compound([("pattern", Tag::String("a:b:c".into())), ("color", Tag::String("blue".into()))])]),
            Tag::List(vec![Tag::compound([("pattern", Tag::String("minecraft:base".into())), ("color", Tag::String("bogus".into()))])])] {
            assert!(read_design("shield", None, Some(invalid)).is_err());
        }
        assert!(read_design("shield", Some(Tag::String("bogus".into())), None).is_err());
    }

    #[test]
    fn failed_import_write_preserves_draft_history_and_selection() {
        use crate::screens::kits::tests::ReadOnly;
        let f = Box::leak(Box::new(ReadOnly(MockFiles::new())));
        let mut world = snap(Some(GameMode::Creative));
        let mut slots = vec![InventorySlot::Empty; 36];
        slots[3] = InventorySlot::Serialized("{id:red_banner}".into());
        world.inventory_slots = Some(slots);
        let mut s = BannerScreen::new(&f.0, &world);
        s.add_layer("base");
        s.give(false);
        s.editing_layer = Some(0);
        s.files = f;
        let before = s.banners.clone();
        s.refresh_sources(&world, |_, id| read_design(id, None, None));
        s.import(0);
        assert!(s.error.as_deref().unwrap().contains("disk full"));
        assert_eq!(s.banners, before);
        assert_eq!(s.editing_layer, Some(0));
        assert_eq!(Banners::load(f).unwrap(), before);
        let mut foreign = before.clone();
        foreign.draft.base = "PURPLE".into();
        foreign.save(&f.0).unwrap();
        s.files = &f.0;
        s.import(0);
        assert!(s.error.as_deref().unwrap().contains("storage changed"));
        assert_eq!(Banners::load(f).unwrap(), foreign);
        assert_eq!(s.banners, before);
        world.permission_level = None;
        s.refresh_sources(&world, |_, id| read_design(id, None, None));
        assert_eq!(s.give(true), ScreenAction::None);
        assert_eq!(s.banners, before);
    }

    #[test]
    fn failed_load_refuses_edits_and_preserves_original() {
        let f = files();
        f.put(BANNERS_FILE, b"not a banner store".to_vec());
        let mut s = BannerScreen::new(f, &snap(Some(GameMode::Creative)));
        assert!(!s.load_ok);
        assert!(s.commit(|d| d.base = "RED".into()).is_err());
        assert_eq!(s.give(false), ScreenAction::None);
        assert_eq!(f.get(BANNERS_FILE).unwrap(), b"not a banner store".to_vec());
    }

    #[test]
    fn keyboard_add_edit_reorder_remove() {
        let f = files();
        let mut s = BannerScreen::new(f, &snap(Some(GameMode::Creative)));
        // Patterns zone is initial; Enter adds the selected pattern.
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.layers().len(), 1);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.layers().len(), 2);
        // Enter on a layer opens dye editing; choosing a dye applies it.
        s.zone = Zone::Layers;
        s.layer_sel = 1;
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.editing_layer, Some(1));
        assert_eq!(s.zone, Zone::Dye);
        let red = dye_index("RED");
        s.dye_sel = red;
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.layers()[1].dye, "RED");
        assert_eq!(s.editing_layer, None);
        assert_eq!(s.zone, Zone::Layers);
        // Ctrl+Up reorders; Delete removes.
        s.key("key.keyboard.up", 2);
        assert_eq!(s.layers()[0].dye, "RED");
        s.key("key.keyboard.delete", 0);
        assert_eq!(s.layers().len(), 1);
        assert_eq!(Banners::load(f).unwrap().draft.layers.len(), 1);
    }

    #[test]
    fn draw_smoke_and_clip_balance() {
        let f = files();
        let mut s = BannerScreen::new(f, &snap(Some(GameMode::Creative)));
        s.add_layer("stripe_bottom");
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [400.0, 300.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Banner editor"));
        assert!(!d.fills.is_empty());
        assert_eq!(d.clip_depth, 0);
        // open history panel and redraw
        s.toggle_panel(Panel::History);
        let mut d2 = MockDraw::default();
        s.draw(&mut d2, SIZE, [400.0, 300.0], 0);
        assert_eq!(d2.clip_depth, 0);
    }
}
