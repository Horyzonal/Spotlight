//! Settings and per-command capture screens — Java UI parity. Keys come from
//! settings.rs; the coordinator builds `initial` from the registrar reads
//! (`settings::replace_command_key(host)` / `settings::animations(host)`).
//!
//! A toggle persists the Kotlin `.properties` mirror through
//! storage::SpotlightSettings (settings.rs documents that file as the in-mod
//! settings screen's store) and queues `pending_writes` so the coordinator
//! syncs the authoritative registrar via `host.set_setting(MOD_ID, key, value)`
//! — screen methods never see the host. Save failure reverts the flip and
//! toasts, fail-closed like Kotlin's `Cannot save Spotlight settings`.
//!

use mod_api::ConfigFiles;
#[cfg(test)]
use mod_api::ConfigFileError;

use crate::settings;
use crate::storage::{SpotlightSettings, SpotlightOptions, CommandSettings, StoreError};
use crate::settings::hotkeys::{self, HotkeySettings};
use std::cell::Cell;
#[cfg(test)]
use crate::storage;

use super::{button, error_color, fit, in_rect, screen_bg, ScreenAction, TEXT};

const ROWS: [&str; 13] = [
    "replace_key", "animations", "close_key", "grid", "side_preview", "macros", "chat_history",
    "clipboard_history", "recommendations", "palette_size", "animation_speed", "hotkey", "back",
];
const BACK: usize = ROWS.len() - 1;
const HOTKEY: usize = BACK - 1;
const TIPS: [&str; 12] = [
    "Use Minecraft's configured command key (default /) to open Spotlight with / pretyped. OFF keeps vanilla command chat.",
    "Menu, toast, and hover animations. OFF makes everything appear instantly.",
    "After opening Spotlight with its keybind, press that key again to close. Once you start typing, it becomes normal text. OFF always types normally.",
    "Replace the result list with three columns of rectangular cards. Arrow keys navigate the grid.",
    "Show selected-result details beside Spotlight when the window is wide enough.",
    "ON runs macros without arguments immediately. OFF previews them and requires Run.",
    "Keeps decrypted chat in memory per server until Minecraft closes. OFF clears it on disconnect.",
    "Stores only values copied through Spotlight. Never reads external clipboard contents. OFF deletes saved history.",
    "Recommend commands based on your current context when the search is empty.",
    "Palette size: 50–200%. Click or use Left/Right to adjust.",
    "Animation speed: 50–200%. Click or use Left/Right to adjust.",
    "Change the Spotlight opening key. Press Escape to cancel recording.",
];

pub struct SettingsScreen {
    files: &'static dyn ConfigFiles,
    settings: SpotlightSettings,
    options: SpotlightOptions,
    scroll: Cell<f32>,
    size: Cell<[f32; 2]>,
    slider_drag: Option<(usize, u16)>,
    open_key: String,
    keybinds: Vec<mod_api::RegisteredKeyBind>,
    pub recording: bool,
    pub pending_binding: Option<(String, u32)>,
    /// Coordinator: drain via set_setting with decimal percentage strings.
    pub pending_percent_writes: Vec<(&'static str, u16)>,
    /// False when the properties mirror failed to load: toggles disabled.
    available: bool,
    sel: usize,
    error: Option<String>,
    /// Coordinator: `host.set_setting(mod_id, key, value.to_string())` for each,
    /// drained inside the input hook, then cleared.
    pub pending_writes: Vec<(&'static str, bool)>,
}

impl SettingsScreen {
    pub fn new(files: &'static dyn ConfigFiles, initial: SpotlightSettings) -> Self {
        let loaded = SpotlightSettings::load(files).and_then(|_| SpotlightOptions::load(files));
        let (options, available, error) = match loaded {
            Ok(options) => (options, true, None),
            Err(e) => (SpotlightOptions::default(), false, Some(format!("Cannot save Spotlight settings: {e}"))),
        };
        SettingsScreen { files, settings: initial, options, available, sel: 0, error,
            scroll: Cell::new(0.0), size: Cell::new([800.0, 600.0]), slider_drag: None,
            open_key: "Unbound".into(), keybinds: Vec::new(), recording: false, pending_binding: None,
            pending_writes: Vec::new(), pending_percent_writes: Vec::new() }
    }

    /// Initialize the five fields outside the coordinator's SpotlightSettings literal.
    /// Call once after construction, not while a slider preview is active.
    pub fn sync_options(&mut self, host: &dyn mod_api::ClientHost) {
        if !self.available || host.local_player().is_none() { return; }
        self.options = SpotlightOptions {
            close_on_open_key: settings::close_on_open_key(host),
            retain_chat_history: settings::retain_chat_history(host),
            side_preview: settings::side_preview(host),
            palette_size: settings::percent_value(host, settings::PALETTE_SIZE),
            animation_speed: settings::percent_value(host, settings::ANIMATION_SPEED),
        };
    }

    /// Accept both palette IDs and Kotlin's bare focusSetting names. Never activate on focus.
    pub fn focus_setting(&mut self, id: &str) {
        let id = id.strip_prefix("setting:").unwrap_or(id);
        let Some(row) = ROWS[..BACK].iter().position(|name| *name == id) else { return; };
        self.cancel_drag();
        self.recording = false;
        self.sel = row;
        ensure_visible(&self.scroll, self.size.get(), self.sel, ROWS.len());
    }

    pub fn set_keybinds(&mut self, bindings: Vec<mod_api::RegisteredKeyBind>) {
        self.keybinds = bindings;
    }

    pub fn set_binding_label(&mut self, key: &str, modifiers: u32) {
        // The opening key is a physical SDK mapping: Ctrl is not Cmd here.
        self.open_key = match key {
            "" | "key.keyboard.unknown" => "Unbound".into(),
            _ => hotkeys::capture_chord(key, modifiers, false)
                .map(|chord| hotkeys::display_chord(&chord, false)).unwrap_or_else(|| key.to_owned()),
        };
    }

    fn button_rect(size: [f32; 2], row: usize) -> [f32; 4] {
        row_rect(size, row, 0.0, ROWS.len())
    }

    fn rect(&self, size: [f32; 2], row: usize) -> [f32; 4] {
        row_rect(size, row, self.scroll.get(), ROWS.len())
    }

    fn labels(&self) -> [String; ROWS.len()] {
        [
            format!("Replace command key: {}", on_off(self.settings.replace_command_key)),
            format!("Animations: {}", on_off(self.settings.animations)),
            format!("Press open key again to close: {}", on_off(self.options.close_on_open_key)),
            format!("Three-column grid: {}", on_off(self.settings.grid_mode)),
            format!("Side preview: {}", on_off(self.options.side_preview)),
            format!("Run argument-free macros immediately: {}", on_off(self.settings.auto_run_argument_free_macros)),
            format!("Retain chat history per server: {}", on_off(self.options.retain_chat_history)),
            format!("Retain Spotlight clipboard history: {}", on_off(self.settings.retain_clipboard_history)),
            format!("Context recommendations: {}", on_off(self.settings.recommendations)),
            format!("Palette size: {}%", self.options.palette_size),
            format!("Animation speed: {}%", self.options.animation_speed),
            if self.recording { "Press a key · Esc cancels".into() }
            else { format!("Spotlight hotkey: {}", self.open_key) },
            "Back".into(),
        ]
    }

    fn activate(&mut self) -> ScreenAction {
        match self.sel {
            0 => self.toggle(settings::REPLACE_COMMAND_KEY, |s| &mut s.replace_command_key),
            1 => self.toggle(settings::ANIMATIONS, |s| &mut s.animations),
            2 => self.toggle_option(settings::CLOSE_ON_OPEN_KEY, |s| &mut s.close_on_open_key),
            3 => self.toggle(settings::GRID_MODE, |s| &mut s.grid_mode),
            4 => self.toggle_option(settings::SIDE_PREVIEW, |s| &mut s.side_preview),
            5 => self.toggle(settings::AUTO_RUN_ARGUMENT_FREE_MACROS, |s| &mut s.auto_run_argument_free_macros),
            6 => self.toggle_option(settings::RETAIN_CHAT_HISTORY, |s| &mut s.retain_chat_history),
            7 => self.toggle(settings::RETAIN_CLIPBOARD_HISTORY, |s| &mut s.retain_clipboard_history),
            8 => self.toggle(settings::RECOMMENDATIONS, |s| &mut s.recommendations),
            9 | 10 => ScreenAction::None,
            HOTKEY => { self.recording = self.pending_binding.is_none(); ScreenAction::None }
            _ => ScreenAction::Back,
        }
    }

    fn toggle(&mut self, key: &'static str, field: fn(&mut SpotlightSettings) -> &mut bool) -> ScreenAction {
        if !self.available { return ScreenAction::Toast("Spotlight settings unavailable".into()); }
        // The registrar and mirror may differ. Save only the user's intended change.
        let value = !*field(&mut self.settings);
        let result = SpotlightSettings::load(self.files).and_then(|mut mirror| {
            *field(&mut mirror) = value;
            mirror.save(self.files)
        });
        if let Err(e) = result { return self.save_error(e); }
        *field(&mut self.settings) = value;
        self.pending_writes.push((key, value));
        self.error = None;
        if key == settings::RETAIN_CLIPBOARD_HISTORY && !value {
            if let Err(e) = crate::clipboard::ClipboardHistory::default().clear(self.files) {
                let msg = format!("Cannot clear Spotlight clipboard history: {e}");
                self.error = Some(msg.clone());
                return ScreenAction::Toast(msg);
            }
        }
        ScreenAction::None
    }

    fn toggle_option(&mut self, key: &'static str, field: fn(&mut SpotlightOptions) -> &mut bool) -> ScreenAction {
        if !self.available { return ScreenAction::Toast("Spotlight settings unavailable".into()); }
        let value = !*field(&mut self.options);
        let result = SpotlightOptions::load(self.files).and_then(|mut mirror| {
            *field(&mut mirror) = value;
            mirror.save(self.files)
        });
        if let Err(e) = result { return self.save_error(e); }
        *field(&mut self.options) = value;
        self.pending_writes.push((key, value));
        self.error = None;
        ScreenAction::None
    }

    fn save_error(&mut self, error: StoreError) -> ScreenAction {
        let message = format!("Cannot save Spotlight settings: {error}");
        self.error = Some(message.clone());
        ScreenAction::Toast(message)
    }

    fn set_percent(&mut self, value: u16) -> ScreenAction {
        if !self.available { return ScreenAction::Toast("Spotlight settings unavailable".into()); }
        let (key, current) = if self.sel == 9 {
            (settings::PALETTE_SIZE, &mut self.options.palette_size)
        } else {
            (settings::ANIMATION_SPEED, &mut self.options.animation_speed)
        };
        if *current == value { return ScreenAction::None; }
        let result = SpotlightOptions::load(self.files).and_then(|mut mirror| {
            if self.sel == 9 { mirror.palette_size = value; } else { mirror.animation_speed = value; }
            mirror.save(self.files)
        });
        if let Err(e) = result { return self.save_error(e); }
        *current = value;
        self.pending_percent_writes.push((key, value));
        self.error = None;
        ScreenAction::None
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        self.cancel_drag();
        if self.recording {
            if key == "key.keyboard.escape" {
                self.recording = false;
            } else if hotkeys::modifier_bit(key) == 0 {
                let Some(chord) = hotkeys::capture_chord(key, modifiers, false) else {
                    return ScreenAction::Toast("Unsupported opening key · Esc cancels".into());
                };
                if modifiers & 8 != 0 {
                    return ScreenAction::Toast("Controls cannot bind Cmd/Super. Use Ctrl, Shift or Alt · Esc cancels".into());
                }
                self.recording = false;
                self.pending_binding = Some((key.to_owned(), modifiers & 7));
                if let Some(conflict) = registered_conflict(&self.keybinds, &chord, hotkeys::HotkeyContext::Any, true, false) {
                    return ScreenAction::Toast(conflict);
                }
                if self.available && let Ok(commands) = CommandSettings::load(self.files) {
                    if let Some((id, _)) = commands.bindings().find(|(_, b)| b.chord == chord) {
                        return ScreenAction::Toast(format!("Opening key also bound to {id}"));
                    }
                }
            }
            return ScreenAction::None;
        }
        let shift = modifiers & 1 != 0;
        let action = match key {
            "key.keyboard.left" | "key.keyboard.right" if matches!(self.sel, 9 | 10) => {
                let value = if self.sel == 9 { self.options.palette_size } else { self.options.animation_speed };
                self.set_percent((value as i32 + if key == "key.keyboard.left" { -1 } else { 1 }).clamp(50, 200) as u16)
            }
            "key.keyboard.escape" => ScreenAction::Back,
            "key.keyboard.up" => {
                self.sel = self.sel.saturating_sub(1);
                ScreenAction::None
            }
            "key.keyboard.down" => {
                self.sel = (self.sel + 1).min(BACK);
                ScreenAction::None
            }
            "key.keyboard.tab" => {
                self.sel = (self.sel + if shift { BACK } else { 1 }) % ROWS.len();
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => self.activate(),
            _ => ScreenAction::None,
        };
        ensure_visible(&self.scroll, self.size.get(), self.sel, ROWS.len());
        action
    }

    pub fn ch(&mut self, _c: char) {}

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        self.cancel_drag();
        self.size.set(size);
        self.recording = false;
        for index in 0..ROWS.len() {
            let rect = self.rect(size, index);
            if in_viewport(size, mouse) && (self.available || index >= HOTKEY) && in_rect(mouse, rect) {
                self.sel = index;
                if matches!(index, 9 | 10) {
                    return self.set_percent(slider_value(rect, mouse[0]));
                }
                return self.activate();
            }
        }
        ScreenAction::None
    }

    /// Optional coordinator drag routing; plain click remains a committed fallback.
    pub fn begin_drag(&mut self, mouse: [f32; 2], size: [f32; 2]) -> bool {
        self.cancel_drag();
        self.size.set(size);
        if !self.available { return false; }
        for row in [9, 10] {
            let rect = self.rect(size, row);
            if in_viewport(size, mouse) && in_rect(mouse, rect) {
                self.recording = false;
                self.sel = row;
                let before = if row == 9 { self.options.palette_size } else { self.options.animation_speed };
                self.slider_drag = Some((row, before));
                self.drag(mouse, size);
                return true;
            }
        }
        false
    }

    pub fn drag(&mut self, mouse: [f32; 2], size: [f32; 2]) {
        if let Some((row, _)) = self.slider_drag {
            let rect = self.rect(size, row);
            if !mouse[0].is_finite() { return; }
            let value = slider_value(rect, mouse[0]);
            if row == 9 { self.options.palette_size = value; } else { self.options.animation_speed = value; }
        }
    }

    pub fn release(&mut self) -> ScreenAction {
        if let Some((row, before)) = self.slider_drag {
            let value = if row == 9 { self.options.palette_size } else { self.options.animation_speed };
            self.cancel_drag();
            self.sel = row;
            if value != before { return self.set_percent(value); }
        }
        ScreenAction::None
    }

    pub fn cancel_drag(&mut self) {
        if let Some((row, before)) = self.slider_drag.take() {
            if row == 9 { self.options.palette_size = before; } else { self.options.animation_speed = before; }
        }
    }

    pub fn scroll(&mut self, delta: f64) {
        self.cancel_drag();
        scroll_rows(&self.scroll, self.size.get(), delta, ROWS.len());
    }

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        if self.size.replace(size) != size {
            ensure_visible(&self.scroll, size, self.sel, ROWS.len());
        }
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let y = Self::button_rect(size, 0)[1];
        let title = "Spotlight settings";
        let x = ((size[0] - d.text_width(title)) / 2.0).floor().max(10.0);
        d.text(title, [x, y - 24.0], TEXT, false);
        if let Some(e) = &self.error {
            let msg = fit(d, e, (size[0] - 20.0).max(0.0));
            d.text(&msg, [10.0, size[1] - 30.0], error_color(), false);
        }
        let mut tip = None;
        let clipped = clip_rows(d, size, ROWS.len());
        for (row, label) in self.labels().iter().enumerate() {
            let rect = self.rect(size, row);
            if !visible(size, rect) && !(clipped && intersects(size, rect)) { continue; }
            let enabled = self.available || row >= HOTKEY;
            button(d, rect, label, mouse, self.sel == row, enabled);
            if matches!(row, 9 | 10) {
                let value = if row == 9 { self.options.palette_size } else { self.options.animation_speed };
                let [x, y, w, _] = rect;
                let travel = (w - 8.0).max(0.0);
                let offset = (travel * (value - 50) as f32 / 150.0).floor();
                let accent = super::color(if enabled { crate::themes::ThemeColor::Accent } else { crate::themes::ThemeColor::Border });
                d.fill([x + 4.0, y + 17.0, travel, 1.0], super::color(crate::themes::ThemeColor::Border));
                d.fill([x + 4.0, y + 17.0, offset, 1.0], accent);
                d.fill([x + offset, y + 15.0, w.min(8.0), 4.0], accent);
            }
            if in_viewport(size, mouse) && in_rect(mouse, rect) { tip = TIPS.get(row); }
        }
        if clipped { let _ = d.pop_clip(); }
        draw_footer(d, size, self.scroll.get(), ROWS.len(), "Tab / ↑↓ Navigate · Enter Select · ←→ Adjust · Esc Back");
        if let Some(text) = tip {
            let _ = d.gui_tooltip(&[mod_api::Text::literal(*text)], mouse);
        }
    }
}

fn slider_value(rect: [f32; 4], x: f32) -> u16 {
    let fraction = ((x - rect[0] - 4.0) / (rect[2] - 8.0).max(1.0)).clamp(0.0, 1.0);
    50 + (fraction * 150.0).round() as u16
}

fn draw_footer(d: &mut dyn mod_api::DrawContext, size: [f32; 2], scroll: f32, rows: usize, hint: &str) {
    let max = max_scroll(size, rows);
    if max > 0.0 {
        let [x, _, width, _] = row_rect(size, 0, 0.0, rows);
        let track = (size[1] - 76.0).max(1.0);
        let thumb = (track * track / (track + max)).max(8.0).min(track);
        let bar = x + width + 4.0;
        d.fill([bar, 32.0, 2.0, track], super::color(crate::themes::ThemeColor::Border));
        d.fill([bar, 32.0 + (track - thumb) * scroll / max, 2.0, thumb], super::color(crate::themes::ThemeColor::Accent));
    }
    let hint = fit(d, hint, (size[0] - 20.0).max(0.0));
    d.text(&hint, [10.0, size[1] - 14.0], TEXT, false);
}

fn row_rect([width, height]: [f32; 2], row: usize, scroll: f32, rows: usize) -> [f32; 4] {
    let w = (width - 20.0).clamp(1.0, 360.0);
    let top = ((height - 44.0 - (rows as f32 * 26.0 - 6.0)) / 2.0).floor().max(32.0);
    [((width - w) / 2.0).floor(), top + row as f32 * 26.0 - scroll, w, 20.0]
}

fn clip_rows(d: &mut dyn mod_api::DrawContext, size: [f32; 2], rows: usize) -> bool {
    max_scroll(size, rows) > 0.0 && size[1] > 76.0
        && d.push_clip([0.0, 32.0, size[0], size[1] - 76.0]).is_ok()
}

fn intersects(size: [f32; 2], rect: [f32; 4]) -> bool {
    rect[1] + rect[3] > 32.0 && rect[1] < size[1] - 44.0
}

fn in_viewport(size: [f32; 2], mouse: [f32; 2]) -> bool {
    mouse[1] >= 32.0 && mouse[1] < size[1] - 44.0
}

fn visible(size: [f32; 2], rect: [f32; 4]) -> bool {
    rect[1] >= 32.0 && rect[1] + rect[3] <= size[1] - 44.0
}

fn max_scroll(size: [f32; 2], rows: usize) -> f32 {
    (rows as f32 * 26.0 - 6.0 - (size[1] - 76.0).max(20.0)).max(0.0)
}

fn scroll_rows(scroll: &Cell<f32>, size: [f32; 2], delta: f64, rows: usize) {
    if delta.is_finite() { scroll.set((scroll.get() - delta as f32 * 26.0).clamp(0.0, max_scroll(size, rows))); }
}

fn ensure_visible(scroll: &Cell<f32>, size: [f32; 2], row: usize, rows: usize) {
    let rect = row_rect(size, row, scroll.get(), rows);
    if rect[1] < 32.0 { scroll.set(scroll.get() + rect[1] - 32.0); }
    else if rect[1] + 20.0 > size[1] - 44.0 { scroll.set(scroll.get() + rect[1] + 20.0 - (size[1] - 44.0)); }
    scroll_rows(scroll, size, 0.0, rows);
}

/// Registered shortcuts are advisory, unlike duplicate Spotlight command chords.
fn registered_conflict(bindings: &[mod_api::RegisteredKeyBind], chord: &str, context: hotkeys::HotkeyContext,
    opening: bool, mac: bool) -> Option<String> {
    use mod_api::KeyConflictContext;
    let scene = match context {
        hotkeys::HotkeyContext::InGame => KeyConflictContext::InGame,
        hotkeys::HotkeyContext::Gui => KeyConflictContext::Gui,
        hotkeys::HotkeyContext::Any => KeyConflictContext::Universal,
    };
    let other = bindings.iter().find(|binding| {
        !(opening && binding.owner == crate::MOD_ID && binding.id == "palette")
            && scene.conflicts(binding.context)
            && hotkeys::capture_chord(&binding.key, binding.modifiers, mac).as_deref() == Some(chord)
    })?;
    let label = if other.label.is_empty() { &other.id } else { &other.label };
    Some(format!("Warning: {} conflicts with {label}.", hotkeys::display_chord(chord, mac)))
}

/// Coordinator: construct from a command's current binding; route input here
/// instead of global hotkeys. Back restores the parent; reload live bindings.
pub struct HotkeyCaptureScreen {
    files: &'static dyn ConfigFiles,
    command_id: String,
    title: String,
    existing: CommandSettings,
    keybinds: Vec<mod_api::RegisteredKeyBind>,
    warning: Option<String>,
    held_modifiers: u32,
    chord: String,
    options: HotkeySettings,
    recording: bool,
    preview: String,
    error: Option<String>,
    sel: usize,
    mac: bool,
    saved: bool,
    retry_clear: bool,
    scroll: Cell<f32>,
    size: Cell<[f32; 2]>,
}

impl HotkeyCaptureScreen {
    pub fn new(files: &'static dyn ConfigFiles, command_id: String, title: String, mac: bool) -> Result<Self, StoreError> {
        crate::storage::text(&command_id, "Command ID", 128)?;
        let settings = CommandSettings::load(files)?;
        let binding = settings.binding(&command_id).cloned().unwrap_or_default();
        let recording = binding.chord.is_empty();
        let mut screen = Self { files, command_id, title, chord: binding.chord, options: binding.options, recording,
            existing: settings, keybinds: Vec::new(), warning: None, held_modifiers: 0,
            preview: String::new(), error: None, sel: if recording { 0 } else { 1 }, mac, saved: false, retry_clear: false,
            scroll: Cell::new(0.0), size: Cell::new([800.0, 600.0]) };
        screen.update_warning();
        Ok(screen)
    }

    pub fn is_recording(&self) -> bool { self.recording }

    pub fn set_keybinds(&mut self, bindings: Vec<mod_api::RegisteredKeyBind>) {
        self.keybinds = bindings;
        self.update_warning();
    }

    fn update_warning(&mut self) {
        self.warning = if self.chord.is_empty() { None }
        else if let Some((id, _)) = self.existing.bindings().find(|(id, b)| *id != self.command_id && b.chord == self.chord) {
            Some(format!("Hotkey already assigned: {id}"))
        } else if matches!(self.chord.as_str(), "W" | "A" | "S" | "D" | "E" | "T" | "SPACE") {
            Some(format!("Warning: {} conflicts with default gameplay controls.", self.chord))
        } else {
            registered_conflict(&self.keybinds, &self.chord, self.options.context, false, self.mac)
        };
    }

    fn enabled(&self, row: usize) -> bool {
        (row != 4 || self.chord.contains('+')) && (row != 6 || !self.chord.is_empty())
    }

    fn persist(&mut self, clear: bool) -> ScreenAction {
        if self.saved { return ScreenAction::Back; }
        let initial = self.existing.binding(&self.command_id).cloned().unwrap_or_default();
        if !clear && self.chord == initial.chord && (self.chord.is_empty() || self.options == initial.options) {
            return ScreenAction::Back;
        }
        // Reload before editing, preserving aliases and other commands changed elsewhere.
        let result = CommandSettings::load(self.files).and_then(|mut settings| settings.set_hotkey(
            self.files, &self.command_id, if clear { "" } else { &self.chord },
            if clear { HotkeySettings::default() } else { self.options }));
        match result {
            Ok(()) => { self.saved = true; ScreenAction::Back }
            Err(e) => {
                self.retry_clear = clear;
                self.recording = false;
                let message = format!("Cannot save hotkey: {e}");
                self.error = Some(message.clone());
                ScreenAction::Toast(message)
            }
        }
    }

    fn activate(&mut self) -> ScreenAction {
        if self.sel < 6 {
            self.retry_clear = false;
            self.error = None;
        }
        match self.sel {
            0 => { self.recording = !self.recording; self.preview.clear(); self.held_modifiers = 0; }
            1 => self.options.activate_on = self.options.activate_on.next(),
            2 => self.options.context = self.options.context.next(),
            3 => self.options.allow_extra_keys = !self.options.allow_extra_keys,
            4 if self.chord.contains('+') => self.options.order_sensitive = !self.options.order_sensitive,
            5 => self.options = HotkeySettings::default(),
            6 if !self.chord.is_empty() => return self.persist(true),
            7 => return self.persist(self.retry_clear),
            _ => {}
        }
        self.update_warning();
        ScreenAction::None
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        if self.recording {
            let bit = hotkeys::modifier_bit(key);
            if key == "key.keyboard.escape" && modifiers & 15 == 0 {
                self.recording = false;
            } else if bit != 0 {
                let side = if key.starts_with("key.keyboard.right.") { 4 } else { 0 };
                self.held_modifiers |= bit << side;
                self.preview = hotkeys::modifier_names(modifiers | bit, self.mac).join("+");
                return ScreenAction::None;
            } else if let Some(chord) = hotkeys::capture_chord(key, modifiers, self.mac) {
                self.chord = chord;
                self.recording = false;
                self.error = None;
                self.update_warning();
            } else { return ScreenAction::None; }
            self.preview.clear();
            self.held_modifiers = 0;
            self.sel = 1;
            ensure_visible(&self.scroll, self.size.get(), self.sel, 8);
            return ScreenAction::None;
        }
        match key {
            "key.keyboard.escape" if self.error.is_some() && modifiers & 1 != 0 => return ScreenAction::Back,
            "key.keyboard.escape" => return self.persist(self.retry_clear),
            "key.keyboard.up" | "key.keyboard.down" | "key.keyboard.tab" => {
                let reverse = key == "key.keyboard.up" || (key == "key.keyboard.tab" && modifiers & 1 != 0);
                loop {
                    if key != "key.keyboard.tab" && self.sel == if reverse { 0 } else { 7 } { break; }
                    self.sel = (self.sel + if reverse { 7 } else { 1 }) % 8;
                    if self.enabled(self.sel) { break; }
                }
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => return self.activate(),
            _ => {}
        }
        ensure_visible(&self.scroll, self.size.get(), self.sel, 8);
        ScreenAction::None
    }

    /// SDK release modifiers may still contain the released bit (GLFW semantics).
    pub fn key_released(&mut self, key: &str, modifiers: u32) {
        let bit = hotkeys::modifier_bit(key);
        if self.recording && bit != 0 {
            let side = if key.starts_with("key.keyboard.right.") { 4 } else { 0 };
            self.held_modifiers &= !(bit << side);
            let opposite = (self.held_modifiers >> (4 - side)) & bit;
            self.preview = hotkeys::modifier_names((modifiers & !bit) | opposite, self.mac).join("+");
        }
    }
    pub fn ch(&mut self, _c: char) {}
    pub fn tick(&mut self) {}
    pub fn scroll(&mut self, delta: f64) { scroll_rows(&self.scroll, self.size.get(), delta, 8); }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        self.size.set(size);
        for row in 0..8 {
            let rect = row_rect(size, row, self.scroll.get(), 8);
            if self.enabled(row) && in_viewport(size, mouse) && in_rect(mouse, rect) {
                if row != 0 { self.recording = false; self.preview.clear(); self.held_modifiers = 0; }
                self.sel = row;
                return self.activate();
            }
        }
        ScreenAction::None
    }

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        if self.size.replace(size) != size { ensure_visible(&self.scroll, size, self.sel, 8); }
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let title = fit(d, &self.title, (size[0] - 20.0).max(0.0));
        d.text(&title, [10.0, 8.0], TEXT, false);
        if let Some(message) = self.error.as_ref().or(self.warning.as_ref()) {
            let message = fit(d, message, (size[0] - 20.0).max(0.0));
            d.text(&message, [10.0, size[1] - 30.0], error_color(), false);
        }
        let record = if self.recording {
            if self.preview.is_empty() { "Press a key combo… (Esc cancels)".into() }
            else { format!("Recording: {}…", hotkeys::display_chord(&self.preview, self.mac)) }
        } else if self.chord.is_empty() { "Keybind: None · Click to record".into() }
        else { format!("Keybind: {} · Click to rebind", hotkeys::display_chord(&self.chord, self.mac)) };
        let labels = [record, format!("Activate on: {}", self.options.activate_on.label()),
            format!("Context: {}", self.options.context.label()), format!("Allow extra keys: {}", on_off(self.options.allow_extra_keys)),
            if self.chord.contains('+') { format!("Order sensitive: {}", on_off(self.options.order_sensitive)) }
                else { "Order sensitive: N/A (single key)".into() },
            "Reset options".into(), "Clear binding".into(), "Done · Esc".into()];
        let tips = ["Click to record; any non-modifier key binds. macOS Cmd and Ctrl capture as CTRL.",
            "Press, Release, or Both transitions. Held keys do not repeat.",
            "In-game, Menu, or Both contexts.", "ON allows extra held keys, including walking. OFF requires an exact match.",
            "ON requires chord order: modifiers before the main key.", "Restore options without changing the binding.",
            "Remove the binding and its options; preserve the alias.", "Save binding and options; return to parent."];
        let clipped = clip_rows(d, size, 8);
        let mut tip = None;
        for (row, label) in labels.iter().enumerate() {
            let rect = row_rect(size, row, self.scroll.get(), 8);
            if !visible(size, rect) && !(clipped && intersects(size, rect)) { continue; }
            button(d, rect, label, mouse, self.sel == row, self.enabled(row));
            if in_viewport(size, mouse) && in_rect(mouse, rect) { tip = Some(tips[row]); }
        }
        if clipped { let _ = d.pop_clip(); }
        if let Some(tip) = tip { let _ = d.gui_tooltip(&[mod_api::Text::literal(tip)], mouse); }
        let hint = if self.recording { "Press key combo to bind · Esc cancels recording" }
            else if self.retry_clear { "Esc Retry clear · Shift+Esc Discard changes" }
            else if self.error.is_some() { "Esc Retry · Shift+Esc Discard changes" }
            else { "Tab / Enter Edit options · Esc Save & Close" };
        draw_footer(d, size, self.scroll.get(), 8, hint);
    }
}

fn on_off(on: bool) -> &'static str {
    if on { "ON" } else { "OFF" }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::screens::mock::MockDraw;
    use crate::storage::tests::MockFiles;
    use mod_api::{ConfigEntry, ConfigPath, ConfigStat};

    const SIZE: [f32; 2] = [800.0, 600.0];

    fn files() -> &'static MockFiles {
        Box::leak(Box::new(MockFiles::new()))
    }

    fn screen(f: &'static dyn ConfigFiles) -> SettingsScreen {
        SettingsScreen::new(f, SpotlightSettings::default())
    }

    /// Writes always fail; reads delegate (exercises the revert path).
    struct FailFiles(MockFiles);

    impl ConfigFiles for FailFiles {
        fn read(&self, file: &ConfigPath) -> Result<Vec<u8>, ConfigFileError> {
            self.0.read(file)
        }
        fn write(&self, _file: &ConfigPath, _bytes: &[u8]) -> Result<(), ConfigFileError> {
            Err(ConfigFileError::Io("disk full".into()))
        }
        fn list(&self, folder: &ConfigPath, after: Option<&str>, limit: u32) -> Result<Vec<ConfigEntry>, ConfigFileError> {
            self.0.list(folder, after, limit)
        }
        fn stat(&self, path: &ConfigPath) -> Result<Option<ConfigStat>, ConfigFileError> {
            self.0.stat(path)
        }
        fn delete(&self, file: &ConfigPath) -> Result<(), ConfigFileError> {
            self.0.delete(file)
        }
    }

    #[test]
    fn search_focus_scrolls_to_control_and_binding_requires_confirmation() {
        let mut s = screen(files());
        let small = [320.0, 200.0];
        for &(id, _, _) in crate::palette_model::SETTINGS {
            s.sel = BACK;
            s.focus_setting(id);
            s.draw(&mut MockDraw::default(), small, [0.0, 0.0], 0);
            assert_ne!(s.sel, BACK, "{id}");
            assert!(visible(small, s.rect(small, s.sel)), "{id}");
        }
        assert_eq!(s.sel, HOTKEY);
        assert!(s.pending_binding.is_none());
        s.key("key.keyboard.enter", 0);
        s.key("key.keyboard.escape", 0);
        assert!(s.pending_binding.is_none());
        s.key("key.keyboard.enter", 0);
        s.key("key.keyboard.left.control", 2);
        s.key("key.keyboard.k", 2);
        assert_eq!(s.pending_binding, Some(("key.keyboard.k".into(), 2)));
    }

    #[test]
    fn toggle_persists_mirror_and_queues_registrar_write() {
        let f = files();
        let mut s = screen(f);
        assert!(!s.settings.replace_command_key); // Kotlin default OFF
        assert!(s.settings.animations); // Kotlin default ON
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::None);
        assert!(s.settings.replace_command_key);
        assert_eq!(s.pending_writes, vec![(settings::REPLACE_COMMAND_KEY, true)]);
        // Properties mirror round-trips through storage.
        let stored = SpotlightSettings::load(f).unwrap();
        assert!(stored.replace_command_key);
        assert!(stored.animations);
        // Animations toggle.
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.enter", 0);
        assert!(!s.settings.animations);
        assert_eq!(s.pending_writes.last(), Some(&(settings::ANIMATIONS, false)));
        assert!(!SpotlightSettings::load(f).unwrap().animations);
        s.sel = 3;
        s.key("key.keyboard.enter", 0);
        s.sel = 5;
        s.key("key.keyboard.enter", 0);
        let stored = SpotlightSettings::load(f).unwrap();
        assert!(stored.grid_mode && stored.auto_run_argument_free_macros);
        assert!(s.pending_writes.contains(&(settings::GRID_MODE, true)));
        assert!(s.pending_writes.contains(&(settings::AUTO_RUN_ARGUMENT_FREE_MACROS, true)));
    }

    #[test]
    fn save_failure_reverts_and_toasts() {
        let f = Box::leak(Box::new(FailFiles(MockFiles::new())));
        let mut s = screen(f);
        let action = s.key("key.keyboard.enter", 0);
        assert!(matches!(action, ScreenAction::Toast(t) if t.starts_with("Cannot save Spotlight settings:")));
        assert!(!s.settings.replace_command_key); // reverted
        assert!(s.pending_writes.is_empty());
        assert!(s.error.is_some());
    }

    #[test]
    fn corrupt_mirror_disables_toggles() {
        let f = files();
        f.put(storage::SETTINGS_FILE, b"replaceCommandKey=maybe\n".to_vec());
        let mut s = screen(f);
        assert!(!s.available);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Toast("Spotlight settings unavailable".into()));
        assert!(s.pending_writes.is_empty());
        // Back still works.
        for _ in 0..BACK { s.key("key.keyboard.down", 0); }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Back);
    }

    #[test]
    fn navigation_and_escape() {
        let f = files();
        let mut s = screen(f);
        s.key("key.keyboard.tab", 0);
        assert_eq!(s.sel, 1);
        s.key("key.keyboard.tab", 1); // shift
        assert_eq!(s.sel, 0);
        s.key("key.keyboard.up", 0);
        assert_eq!(s.sel, 0);
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.down", 0);
        assert_eq!(s.sel, 3);
        s.key("key.keyboard.down", 0);
        assert_eq!(s.sel, 4);
        for _ in 4..BACK { s.key("key.keyboard.down", 0); }
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Back);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
    }

    #[test]
    fn click_toggles_and_backs() {
        let f = files();
        let mut s = screen(f);
        let r = SettingsScreen::button_rect(SIZE, 1);
        assert_eq!(r, [220.0, 138.0, 360.0, 20.0]);
        assert_eq!(s.click([225.0, r[1] + r[3] + 1.0], SIZE), ScreenAction::None);
        assert!(s.pending_writes.is_empty());
        assert_eq!(s.click([r[0] + 5.0, r[1] + 5.0], SIZE), ScreenAction::None);
        assert!(!s.settings.animations);
        let back = SettingsScreen::button_rect(SIZE, BACK);
        assert_eq!(s.click([back[0] + 5.0, back[1] + 5.0], SIZE), ScreenAction::Back);
        assert_eq!(s.click([0.0, 0.0], SIZE), ScreenAction::None);
    }

    #[test]
    fn clipboard_off_removes_saved_history() {
        let f = files();
        let mut s = screen(f);
        let r = SettingsScreen::button_rect(SIZE, 7);
        s.click([r[0] + 5.0, r[1] + 5.0], SIZE);
        assert!(s.settings.retain_clipboard_history);
        let mut history = crate::clipboard::ClipboardHistory::default();
        history.add(f, true, "copied", 1);
        assert!(history.error.is_none());
        assert_eq!(s.key("key.keyboard.space", 0), ScreenAction::None);
        assert_eq!(s.pending_writes.last(), Some(&(settings::RETAIN_CLIPBOARD_HISTORY, false)));
        let mut restored = crate::clipboard::ClipboardHistory::default();
        restored.load(f, true);
        assert!(restored.error.is_none() && restored.entries.is_empty());
    }

    #[test]
    fn supplemental_toggles_percentages_scroll_and_rollback() {
        let f = files();
        let mut s = screen(f);
        for row in [2, 4, 6] { s.sel = row; assert_eq!(s.activate(), ScreenAction::None); }
        let options = SpotlightOptions::load(f).unwrap();
        assert!(!options.close_on_open_key && options.side_preview && options.retain_chat_history);
        assert!(s.pending_writes.contains(&(settings::CLOSE_ON_OPEN_KEY, false)));
        assert!(s.pending_writes.contains(&(settings::RETAIN_CHAT_HISTORY, true)));
        s.sel = 9;
        s.key("key.keyboard.right", 0);
        assert_eq!(s.options.palette_size, 101);
        assert_eq!(s.pending_percent_writes, vec![(settings::PALETTE_SIZE, 101)]);
        s.sel = 10;
        let rect = s.rect(SIZE, 10);
        s.click([rect[0] + rect[2] - 4.0, rect[1] + 5.0], SIZE);
        assert_eq!(SpotlightOptions::load(f).unwrap().animation_speed, 200);
        s.key("key.keyboard.right", 0);
        assert_eq!(s.options.animation_speed, 200);
        let small = [320.0, 200.0];
        s.draw(&mut MockDraw::default(), small, [0.0, 0.0], 0);
        s.key("key.keyboard.down", 0);
        assert_eq!(s.sel, HOTKEY);
        s.key("key.keyboard.down", 0);
        assert!(visible(small, s.rect(small, BACK)));
        s.scroll(100.0);
        assert_eq!(s.scroll.get(), 0.0);
        s.scroll(-100.0);
        let rect = s.rect(small, BACK);
        assert_eq!(s.click([rect[0] + 5.0, rect[1] + 5.0], small), ScreenAction::Back);
        let f = Box::leak(Box::new(FailFiles(MockFiles::new())));
        let mut s = screen(f);
        s.sel = 2;
        assert!(matches!(s.activate(), ScreenAction::Toast(_)));
        assert!(s.options.close_on_open_key);
        s.sel = 9;
        assert!(matches!(s.key("key.keyboard.right", 0), ScreenAction::Toast(_)));
        assert_eq!(s.options.palette_size, 100);
        assert!(s.pending_writes.is_empty() && s.pending_percent_writes.is_empty());
    }

    #[test]
    fn slider_drag_commits_only_on_release_and_rolls_back_on_failure() {
        let f = files();
        let mut s = screen(f);
        let rect = s.rect(SIZE, 9);
        assert!(s.begin_drag([rect[0] + 4.0, rect[1] + 5.0], SIZE));
        s.drag([rect[0] + rect[2], rect[1]], SIZE);
        assert_eq!(s.options.palette_size, 200);
        assert_eq!(SpotlightOptions::load(f).unwrap().palette_size, 100);
        assert!(s.pending_percent_writes.is_empty());
        assert_eq!(s.release(), ScreenAction::None);
        assert_eq!(SpotlightOptions::load(f).unwrap().palette_size, 200);
        assert_eq!(s.pending_percent_writes, vec![(settings::PALETTE_SIZE, 200)]);
        assert!(s.begin_drag([rect[0] + 4.0, rect[1] + 5.0], SIZE));
        s.cancel_drag();
        assert_eq!(s.options.palette_size, 200);
        let f = Box::leak(Box::new(FailFiles(MockFiles::new())));
        let mut s = screen(f);
        assert!(s.begin_drag([rect[0] + 4.0, rect[1] + 5.0], SIZE));
        assert!(matches!(s.release(), ScreenAction::Toast(_)));
        assert_eq!(s.options.palette_size, 100);
        assert!(s.pending_percent_writes.is_empty());
    }

    #[test]
    fn capture_records_options_saves_clears_and_preserves_aliases() {
        let f = files();
        let mut bindings = CommandSettings::default();
        bindings.set_alias(f, "command", "alias").unwrap();
        let mut s = HotkeyCaptureScreen::new(f, "command".into(), "Bind command".into(), true).unwrap();
        assert!(s.is_recording());
        s.key("key.keyboard.left.shift", 1);
        assert_eq!(s.preview, "SHIFT");
        s.key_released("key.keyboard.left.shift", 1);
        assert!(s.preview.is_empty());
        s.key("key.keyboard.escape", 16); // lock bits do not block cancel
        assert!(!s.is_recording());
        assert!(s.chord.is_empty());
        s.sel = 0;
        s.activate();
        s.key("key.keyboard.k", 8 | 1);
        assert_eq!(s.chord, "CTRL+SHIFT+K");
        assert!(!s.is_recording());
        for row in [1, 2, 3, 4] { s.sel = row; s.activate(); }
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        let stored = CommandSettings::load(f).unwrap();
        let binding = stored.binding("command").unwrap();
        assert_eq!(binding.alias, "alias");
        assert_eq!(binding.chord, "CTRL+SHIFT+K");
        assert_eq!(binding.options.activate_on, hotkeys::HotkeyAction::Release);
        assert_eq!(binding.options.context, hotkeys::HotkeyContext::Gui);
        assert!(!binding.options.allow_extra_keys && binding.options.order_sensitive);
        let mut s = HotkeyCaptureScreen::new(f, "command".into(), "Bind command".into(), false).unwrap();
        s.sel = 5; s.activate();
        assert_eq!(s.options, HotkeySettings::default());
        s.sel = 6;
        assert_eq!(s.activate(), ScreenAction::Back);
        let stored = CommandSettings::load(f).unwrap();
        assert_eq!(stored.resolve_alias("ALIAS"), Some("command"));
        assert!(stored.binding("command").unwrap().chord.is_empty());
    }

    #[test]
    fn capture_duplicate_and_save_failures_keep_editor_open() {
        let f = files();
        let mut bindings = CommandSettings::default();
        bindings.set_hotkey(f, "other", "K", HotkeySettings::default()).unwrap();
        let bytes = f.get(storage::COMMANDS_FILE).unwrap();
        let mut s = HotkeyCaptureScreen::new(f, "command".into(), "Bind command".into(), false).unwrap();
        s.key("key.keyboard.k", 0);
        assert!(matches!(s.key("key.keyboard.escape", 0), ScreenAction::Toast(t) if t.contains("already assigned")));
        assert!(!s.saved);
        assert_eq!(f.get(storage::COMMANDS_FILE).unwrap(), bytes);
        let mut draw = MockDraw::default();
        s.draw(&mut draw, SIZE, [0.0, 0.0], 0);
        assert!(draw.texts.iter().any(|(text, _, _)| text == "Keybind: K · Click to rebind"));
        let f = Box::leak(Box::new(FailFiles(MockFiles::new())));
        let before = bindings.clone();
        assert!(bindings.set_hotkey(f, "other", "L", HotkeySettings::default()).is_err());
        assert_eq!(bindings, before); // failed writes cannot advance revision or replace bindings
        assert!(bindings.set_alias(f, "other", "new_alias").is_err());
        assert_eq!(bindings, before);
        let mut s = HotkeyCaptureScreen::new(f, "command".into(), "Bind command".into(), false).unwrap();
        s.key("key.keyboard.escape", 2); // modified Escape binds, not cancel
        assert_eq!(s.chord, "CTRL+ESCAPE");
        assert!(matches!(s.key("key.keyboard.escape", 0), ScreenAction::Toast(t) if t.contains("disk full")));
        assert!(!s.saved);
    }

    #[test]
    fn fractional_scroll_clips_rows_and_rejects_clicks_over_chrome() {
        let small = [300.0, 180.0];
        let mut s = screen(files());
        let mut d = MockDraw::default();
        s.draw(&mut d, small, [0.0, 0.0], 0);
        s.scroll(-0.5);
        s.draw(&mut d, small, [0.0, 0.0], 0);
        assert_eq!(d.clip_depth, 0);
        assert_eq!(d.clips.last(), Some(&[0.0, 32.0, 300.0, 104.0]));
        let rect = s.rect(small, 0);
        assert!(!visible(small, rect) && intersects(small, rect));
        s.click([20.0, 30.0], small);
        assert!(s.pending_writes.is_empty());
        s.click([20.0, 34.0], small);
        assert_eq!(s.pending_writes, [(settings::REPLACE_COMMAND_KEY, true)]);
    }

    #[test]
    fn opening_key_rejects_unsupported_inputs_and_keeps_old_label_until_success() {
        let mut s = screen(files());
        s.set_binding_label("key.keyboard.grave.accent", 0);
        s.focus_setting("hotkey");
        s.key("key.keyboard.enter", 0);
        for (key, bits) in [("key.keyboard.unknown", 0), ("key.keyboard.k", 8)] {
            assert!(matches!(s.key(key, bits), ScreenAction::Toast(_)));
            assert!(s.recording && s.pending_binding.is_none());
        }
        s.key("key.keyboard.right.control", 2);
        s.key("key.keyboard.k", 2 | 48);
        assert_eq!(s.pending_binding.take(), Some(("key.keyboard.k".into(), 2)));
        assert_eq!(s.open_key, "Grave Accent"); // no confirmation from set_keybind
        s.set_binding_label("key.keyboard.k", 2);
        assert_eq!(s.open_key, "Ctrl+K");
        s.key("key.keyboard.enter", 0);
        s.focus_setting("setting:animation_speed");
        assert!(!s.recording);
        s.focus_setting("setting:unknown");
        assert_eq!(s.sel, 10);
    }

    #[test]
    fn focus_cancels_slider_preview_and_preserves_unrelated_mirror_changes() {
        let f = files();
        let mut s = screen(f);
        let rect = s.rect(SIZE, 9);
        assert!(s.begin_drag([rect[0] + 4.0, rect[1] + 5.0], SIZE));
        s.focus_setting("animation_speed");
        assert_eq!(s.release(), ScreenAction::None);
        assert_eq!(s.options.palette_size, 100);
        assert!(s.pending_percent_writes.is_empty());
        f.put(storage::SETTINGS_FILE, b"retainChatHistory=true\npaletteSize=143\ngridMode=true\ncustom=kept\n".to_vec());
        s.key("key.keyboard.right", 0);
        s.focus_setting("setting:animations");
        s.key("key.keyboard.enter", 0);
        let options = SpotlightOptions::load(f).unwrap();
        assert_eq!(options.animation_speed, 101);
        assert_eq!(options.palette_size, 143);
        assert!(options.retain_chat_history);
        assert!(SpotlightSettings::load(f).unwrap().grid_mode);
        assert!(String::from_utf8(f.get(storage::SETTINGS_FILE).unwrap()).unwrap().contains("custom=kept"));
        let invalid = b"retainChatHistory=maybe\n".to_vec();
        f.put(storage::SETTINGS_FILE, invalid.clone());
        s.focus_setting("setting:palette_size");
        assert!(matches!(s.key("key.keyboard.right", 0), ScreenAction::Toast(_)));
        assert_eq!(s.options.palette_size, 100);
        assert_eq!(s.pending_percent_writes, [(settings::ANIMATION_SPEED, 101)]);
        assert_eq!(f.get(storage::SETTINGS_FILE).unwrap(), invalid);
        f.put(storage::SETTINGS_FILE, Vec::new());
        assert_eq!(s.key("key.keyboard.right", 0), ScreenAction::None);
        assert!(s.error.is_none());
        assert_eq!(SpotlightOptions::load(f).unwrap().palette_size, 101);
    }

    #[test]
    fn capture_previews_sided_modifiers_and_skips_disabled_controls() {
        let mut s = HotkeyCaptureScreen::new(files(), "cmd".into(), "Bind".into(), true).unwrap();
        s.key("key.keyboard.left.shift", 1);
        s.key("key.keyboard.right.shift", 1);
        s.key_released("key.keyboard.left.shift", 0);
        assert_eq!(s.preview, "SHIFT");
        s.key_released("key.keyboard.right.shift", 1);
        assert!(s.preview.is_empty());
        s.key("key.keyboard.left.win", 8);
        s.key("key.keyboard.left.alt", 12);
        let mut draw = MockDraw::default();
        s.draw(&mut draw, SIZE, [0.0, 0.0], 0);
        assert!(draw.texts.iter().any(|(label, _, _)| label == "Recording: Cmd+Option…"));
        s.key_released("key.keyboard.left.win", 12);
        assert_eq!(s.preview, "ALT");
        s.key("key.keyboard.w", 0);
        assert!(s.warning.as_deref().unwrap().contains("gameplay"));
        assert_eq!(s.sel, 1);
        s.sel = 3;
        s.key("key.keyboard.tab", 0);
        assert_eq!(s.sel, 5);
        s.key("key.keyboard.tab", 1);
        assert_eq!(s.sel, 3);
        s.sel = 7;
        let small = [280.0, 145.0];
        s.draw(&mut MockDraw::default(), small, [0.0, 0.0], 0);
        assert!(visible(small, row_rect(small, s.sel, s.scroll.get(), 8)));
        s.scroll(100.0);
        assert_eq!(s.scroll.get(), 0.0);
        let rect = row_rect(small, 0, 0.0, 8);
        s.click([rect[0] + 5.0, rect[1] + 5.0], small);
        assert!(s.recording);
    }

    #[test]
    fn command_conflicts_block_save_registered_conflicts_only_warn_in_matching_context() {
        let f = files();
        let mut commands = CommandSettings::default();
        commands.set_hotkey(f, "other", "CTRL+K", Default::default()).unwrap();
        let mut s = HotkeyCaptureScreen::new(f, "cmd".into(), "Bind".into(), true).unwrap();
        s.key("key.keyboard.k", 8);
        assert_eq!(s.warning.as_deref(), Some("Hotkey already assigned: other"));
        assert!(matches!(s.key("key.keyboard.escape", 0), ScreenAction::Toast(_)));
        assert_eq!(s.key("key.keyboard.escape", 1), ScreenAction::Back);
        assert!(CommandSettings::load(f).unwrap().binding("cmd").is_none());
        let mut binding = mod_api::RegisteredKeyBind::default();
        binding.key = "key.keyboard.k".into();
        binding.label = "Open map".into();
        binding.context = mod_api::KeyConflictContext::Gui;
        let mut s = HotkeyCaptureScreen::new(f, "cmd".into(), "Bind".into(), false).unwrap();
        s.set_keybinds(vec![binding.clone()]);
        s.key("key.keyboard.k", 0);
        assert!(s.warning.is_none());
        s.sel = 2;
        s.activate();
        assert!(s.warning.as_deref().unwrap().contains("Open map"));
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        let mut opening = screen(f);
        binding.id = "palette".into();
        binding.owner = crate::MOD_ID.into();
        opening.set_keybinds(vec![binding]);
        opening.focus_setting("hotkey");
        opening.activate();
        assert!(matches!(opening.key("key.keyboard.k", 0), ScreenAction::Toast(t) if t.contains("cmd")));
        assert_eq!(opening.pending_binding, Some(("key.keyboard.k".into(), 0)));
    }

    #[test]
    fn failed_clear_retries_clear_not_the_previous_chord() {
        let f = files();
        let mut commands = CommandSettings::default();
        commands.set_hotkey(f, "cmd", "CTRL+L", Default::default()).unwrap();
        let bytes = f.get(storage::COMMANDS_FILE).unwrap();
        let mut s = HotkeyCaptureScreen::new(f, "cmd".into(), "Bind".into(), false).unwrap();
        f.put(storage::COMMANDS_FILE, b"broken".to_vec());
        s.sel = 6;
        assert!(matches!(s.activate(), ScreenAction::Toast(_)));
        assert_eq!(s.chord, "CTRL+L");
        assert!(s.retry_clear && !s.saved);
        f.put(storage::COMMANDS_FILE, bytes);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        assert!(CommandSettings::load(f).unwrap().binding("cmd").is_none());
    }

    #[test]
    fn capture_retry_after_corruption_and_unchanged_cancel_never_rewrites_data() {
        let f = files();
        let mut s = HotkeyCaptureScreen::new(f, "cmd".into(), "Bind".into(), false).unwrap();
        s.key("key.keyboard.escape", 0);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        assert!(f.get(storage::COMMANDS_FILE).is_none());
        let mut s = HotkeyCaptureScreen::new(f, "cmd".into(), "Bind".into(), false).unwrap();
        s.key("key.keyboard.l", 8);
        f.put(storage::COMMANDS_FILE, b"broken".to_vec());
        assert!(matches!(s.key("key.keyboard.escape", 0), ScreenAction::Toast(_)));
        assert_eq!(f.get(storage::COMMANDS_FILE).unwrap(), b"broken");
        assert!(!s.saved && s.error.is_some());
        let mut commands = CommandSettings::default();
        commands.set_alias(f, "cmd", "saved").unwrap();
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        let commands = CommandSettings::load(f).unwrap();
        let binding = commands.binding("cmd").unwrap();
        assert_eq!(binding.chord, "SUPER+L");
        assert_eq!(binding.alias, "saved");
    }

    #[test]
    fn draw_shows_labels_and_states() {
        let f = files();
        let mut s = screen(f);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [-100.0, -100.0], 0);
        let texts: Vec<&str> = d.texts.iter().map(|(t, _, _)| t.as_str()).collect();
        assert!(texts.contains(&"Spotlight settings"));
        assert!(texts.contains(&"Replace command key: OFF"));
        assert!(texts.contains(&"Animations: ON"));
        assert!(texts.contains(&"Back"));
        assert!(texts.contains(&"Press open key again to close: ON"));
        assert!(texts.contains(&"Retain chat history per server: OFF"));
        assert!(texts.contains(&"Palette size: 100%"));
        assert!(texts.contains(&"Animation speed: 100%"));
        s.key("key.keyboard.enter", 0);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [0.0, 0.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Replace command key: ON"));
    }
}
