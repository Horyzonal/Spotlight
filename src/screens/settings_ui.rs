//! Settings screen — port of ui/SpotlightSettingsScreen.kt: Kotlin
//! toggles plus Back. Keys come from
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
use crate::storage::SpotlightSettings;
#[cfg(test)]
use crate::storage;

use super::{button, error_color, fit, in_rect, screen_bg, ScreenAction, TEXT};

const ROWS: [usize; 7] = [0, 1, 3, 4, 6, 7, 8];
const BACK: usize = ROWS.len() - 1;
const TIPS: [&str; 8] = [
    "Use Minecraft's configured command key (default /) to open Spotlight with / pretyped. OFF keeps vanilla command chat.",
    "Menu, toast, and hover animations. OFF makes everything appear instantly.",
    "After opening Spotlight with its keybind, press that key again to close. Once you start typing, it becomes normal text. OFF always types normally.",
    "Replace the result list with three columns of rectangular cards. Arrow keys navigate the grid.",
    "ON runs macros without arguments immediately. OFF previews them and requires Run.",
    "Keeps decrypted chat in memory per server until Minecraft closes. OFF clears it on disconnect.",
    "Stores only values copied through Spotlight. Never reads external clipboard contents. OFF deletes saved history.",
    "Recommend commands based on your current context when the search is empty.",
];

pub struct SettingsScreen {
    files: &'static dyn ConfigFiles,
    settings: SpotlightSettings,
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
        let (available, error) = match SpotlightSettings::load(files) {
            Ok(_) => (true, None),
            Err(e) => (false, Some(format!("Cannot save Spotlight settings: {e}"))),
        };
        SettingsScreen { files, settings: initial, available, sel: 0, error, pending_writes: Vec::new() }
    }

    fn button_rect([width, height]: [f32; 2], row: usize) -> [f32; 4] {
        let w = (width - 20.0).clamp(1.0, 360.0);
        let y = ((height - 264.0) / 2.0).floor().max(24.0);
        [((width - w) / 2.0).floor(), y + row as f32 * 26.0, w, 20.0]
    }

    fn labels(&self) -> [String; 9] {
        [
            format!("Replace command key: {}", on_off(self.settings.replace_command_key)),
            format!("Animations: {}", on_off(self.settings.animations)),
            "Press open key again to close: Unavailable".into(),
            format!("Three-column grid: {}", on_off(self.settings.grid_mode)),
            format!("Run argument-free macros immediately: {}", on_off(self.settings.auto_run_argument_free_macros)),
            "Retain chat history per server: Unavailable".into(),
            format!("Retain Spotlight clipboard history: {}", on_off(self.settings.retain_clipboard_history)),
            format!("Context recommendations: {}", on_off(self.settings.recommendations)),
            "Back".into(),
        ]
    }

    fn activate(&mut self) -> ScreenAction {
        match self.sel {
            0 => self.toggle(settings::REPLACE_COMMAND_KEY),
            1 => self.toggle(settings::ANIMATIONS),
            2 => self.toggle(settings::GRID_MODE),
            3 => self.toggle(settings::AUTO_RUN_ARGUMENT_FREE_MACROS),
            4 => self.toggle(settings::RETAIN_CLIPBOARD_HISTORY),
            5 => self.toggle(settings::RECOMMENDATIONS),
            _ => ScreenAction::Back,
        }
    }

    fn toggle(&mut self, key: &'static str) -> ScreenAction {
        if !self.available {
            return ScreenAction::Toast("Spotlight settings unavailable".into());
        }
        let before = self.settings;
        match key {
            settings::REPLACE_COMMAND_KEY => self.settings.replace_command_key = !before.replace_command_key,
            settings::ANIMATIONS => self.settings.animations = !before.animations,
            settings::GRID_MODE => self.settings.grid_mode = !before.grid_mode,
            settings::AUTO_RUN_ARGUMENT_FREE_MACROS => self.settings.auto_run_argument_free_macros = !before.auto_run_argument_free_macros,
            settings::RETAIN_CLIPBOARD_HISTORY => self.settings.retain_clipboard_history = !before.retain_clipboard_history,
            settings::RECOMMENDATIONS => self.settings.recommendations = !before.recommendations,
            _ => return ScreenAction::None,
        }
        match self.settings.save(self.files) {
            Ok(()) => {
                let value = match key {
                    settings::REPLACE_COMMAND_KEY => self.settings.replace_command_key,
                    settings::ANIMATIONS => self.settings.animations,
                    settings::GRID_MODE => self.settings.grid_mode,
                    settings::AUTO_RUN_ARGUMENT_FREE_MACROS => self.settings.auto_run_argument_free_macros,
                    settings::RETAIN_CLIPBOARD_HISTORY => self.settings.retain_clipboard_history,
                    settings::RECOMMENDATIONS => self.settings.recommendations,
                    _ => unreachable!(),
                };
                self.pending_writes.push((key, value));
                self.error = None;
                // Only the coordinator owns the live cache. Clear persisted history after saving OFF.
                if key == settings::RETAIN_CLIPBOARD_HISTORY && !value {
                    if let Err(e) = crate::clipboard::ClipboardHistory::default().clear(self.files) {
                        let msg = format!("Cannot clear Spotlight clipboard history: {e}");
                        self.error = Some(msg.clone());
                        return ScreenAction::Toast(msg);
                    }
                }
                ScreenAction::None
            }
            Err(e) => {
                self.settings = before; // fail closed: nothing persisted, nothing flipped
                let msg = format!("Cannot save Spotlight settings: {e}");
                self.error = Some(msg.clone());
                ScreenAction::Toast(msg)
            }
        }
    }

    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        let shift = modifiers & 1 != 0;
        match key {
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
        }
    }

    pub fn ch(&mut self, _c: char) {}

    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        for (index, row) in ROWS.into_iter().enumerate() {
            if (self.available || index == BACK) && in_rect(mouse, Self::button_rect(size, row)) {
                self.sel = index;
                return self.activate();
            }
        }
        ScreenAction::None
    }

    pub fn scroll(&mut self, _delta: f64) {}

    pub fn tick(&mut self) {}

    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], _now_ms: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let y = Self::button_rect(size, 0)[1];
        let title = "Spotlight settings";
        let x = ((size[0] - d.text_width(title)) / 2.0).floor().max(10.0);
        d.text(title, [x, y - 24.0], TEXT, false);
        if let Some(e) = &self.error {
            let msg = fit(d, e, (size[0] - 20.0).max(0.0));
            d.text(&msg, [10.0, y + 234.0], error_color(), false);
        }
        let mut tip = None;
        for (row, label) in self.labels().iter().enumerate() {
            let rect = Self::button_rect(size, row);
            let enabled = row == ROWS[BACK] || (self.available && ROWS.contains(&row));
            button(d, rect, label, mouse, ROWS[self.sel] == row, enabled);
            if in_rect(mouse, rect) { tip = TIPS.get(row); }
        }
        if let Some(text) = tip {
            let _ = d.gui_tooltip(&[mod_api::Text::literal(*text)], mouse);
        }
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
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.enter", 0);
        s.key("key.keyboard.down", 0);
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
        for _ in 0..6 { s.key("key.keyboard.down", 0); }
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
        s.key("key.keyboard.down", 0);
        s.key("key.keyboard.down", 0);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Back);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
    }

    #[test]
    fn click_toggles_and_backs() {
        let f = files();
        let mut s = screen(f);
        let r = SettingsScreen::button_rect(SIZE, 1);
        assert_eq!(r, [220.0, 194.0, 360.0, 20.0]);
        for y in [220.0, 298.0] {
            assert_eq!(s.click([225.0, y], SIZE), ScreenAction::None);
            assert!(s.pending_writes.is_empty());
        }
        assert_eq!(s.click([r[0] + 5.0, r[1] + 5.0], SIZE), ScreenAction::None);
        assert!(!s.settings.animations);
        let back = SettingsScreen::button_rect(SIZE, 8);
        assert_eq!(s.click([back[0] + 5.0, back[1] + 5.0], SIZE), ScreenAction::Back);
        assert_eq!(s.click([0.0, 0.0], SIZE), ScreenAction::None);
    }

    #[test]
    fn clipboard_off_removes_saved_history() {
        let f = files();
        let mut s = screen(f);
        s.click([225.0, 324.0], SIZE);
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
        s.key("key.keyboard.enter", 0);
        let mut d = MockDraw::default();
        s.draw(&mut d, SIZE, [0.0, 0.0], 0);
        assert!(d.texts.iter().any(|(t, _, _)| t == "Replace command key: ON"));
    }
}
