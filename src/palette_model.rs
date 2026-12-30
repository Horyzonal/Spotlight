//! Palette history and shortcut decisions, independent of the UI toolkit.
//! Favorites and recency already live in `storage::Preferences`.

use std::collections::VecDeque;

// Keep registration inside the owned palette modules; lib.rs is managed separately.
#[path = "item_facts.rs"]
pub mod item_facts;
#[path = "search_operators.rs"]
pub mod search_operators;

// PaletteRouting.kt: the ID is also the preferences key and settings focus target.
pub const SETTINGS: &[(&str, &str, &str)] = &[
    ("setting:replace_key", "Replace command key", "Spotlight settings · slash command"),
    ("setting:palette_size", "Palette size", "Spotlight settings · UI scale"),
    ("setting:animation_speed", "Animation speed", "Spotlight settings · transition speed"),
    ("setting:animations", "Animations", "Spotlight settings · reduce animation motion"),
    ("setting:close_key", "Press open key again to close", "Spotlight settings · keyboard"),
    ("setting:grid", "Three-column grid", "Spotlight settings · layout"),
    ("setting:side_preview", "Side preview", "Spotlight settings · selected result details · wide screens"),
    ("setting:macros", "Run argument-free macros immediately", "Spotlight settings"),
    ("setting:chat_history", "Retain chat history per server", "Spotlight settings"),
    ("setting:clipboard_history", "Retain Spotlight clipboard history", "Spotlight settings · local only"),
    ("setting:recommendations", "Context recommendations", "Spotlight settings"),
    ("setting:hotkey", "Spotlight hotkey", "Open keybind keyboard shortcut controls"),
];

pub fn slider_setting(id: &str) -> bool {
    matches!(id, "setting:palette_size" | "setting:animation_speed")
}

pub fn adjustable_setting(id: &str) -> bool {
    id != "setting:hotkey" && SETTINGS.iter().any(|entry| entry.0 == id)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MenuAction {
    Details, Choose, ItemCommand(usize), Copy, Favorite, Hotkey,
    All, Locations, Macros, Selector, Back, Close,
}

pub struct MenuRow {
    pub action: MenuAction,
    pub label: String,
    pub hint: String,
}

impl MenuRow {
    pub fn matches(&self, filter: &str) -> bool {
        self.label.to_lowercase().contains(filter) || self.hint.to_lowercase().contains(filter)
    }
}

#[derive(Debug, Default)]
pub struct CommandHistory {
    commands: VecDeque<String>,
}

impl CommandHistory {
    pub fn record(&mut self, query: &str) {
        if query.trim().is_empty() { return; }
        self.commands.push_front(query.to_owned());
        self.commands.truncate(100);
    }

    pub fn snapshot(&self) -> Vec<String> {
        self.commands.iter().cloned().collect()
    }
}

#[derive(Debug, Default)]
pub struct HistoryNavigation {
    entries: Option<Vec<String>>,
    cursor: Option<usize>,
    draft: String,
    results_mode: bool,
}

impl HistoryNavigation {
    pub fn edited(&mut self) {
        self.entries = None;
        self.cursor = None;
    }

    pub fn up(&mut self, query: &str, history: impl FnOnce() -> Vec<String>) -> Option<String> {
        if self.results_mode { return None; }
        let entries = self.entries.get_or_insert_with(|| {
            self.draft = query.to_owned();
            history()
        });
        if entries.is_empty() { return Some(query.to_owned()); }
        let cursor = self.cursor.map_or(0, |i| (i + 1).min(entries.len() - 1));
        self.cursor = Some(cursor);
        Some(entries[cursor].clone())
    }

    pub fn down(&mut self) -> Option<String> {
        self.results_mode = true;
        let restore = self.cursor.map(|_| self.draft.clone());
        self.edited();
        restore
    }
}

pub fn history_focused(columns: usize, input_focused: bool, row_focused: bool) -> bool {
    input_focused || (columns == 1 && row_focused)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Shortcut {
    All, Locations, Macros, Menu, Alias, Hotkey, Favorite, Catalogs, Selector, Add, Edit, Delete, Sync, Close,
}

/// `primary` means Command on macOS, Control elsewhere. `key` is an uppercase
/// ASCII key, or "F1". Callers normalize toolkit-specific key codes first.
pub fn shortcut(key: &str, primary: bool, shift: bool, alt: bool, locations: bool) -> Option<Shortcut> {
    use Shortcut::*;
    if alt { return None; }
    if !primary { return (key == "F1").then_some(Menu); }
    if shift {
        return match key {
            "A" => Some(Alias), "H" => Some(Hotkey), "D" if locations => Some(Delete), _ => None,
        };
    }
    match key {
        "1" => Some(All), "2" => Some(Locations), "3" => Some(Macros), "K" => Some(Menu),
        "F" => Some(Favorite), "L" => Some(Catalogs), "E" => Some(if locations { Edit } else { Selector }),
        "N" if locations => Some(Add), "S" if locations => Some(Sync), "W" => Some(Close), _ => None,
    }
}

pub fn cycle_tab(current: i32, reverse: bool) -> i32 {
    (i64::from(current) + if reverse { -1 } else { 1 }).rem_euclid(3) as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn history_keeps_duplicates_and_caps_entries() {
        let mut history = CommandHistory::default();
        history.record(" ");
        history.record("same");
        history.record("same");
        assert_eq!(history.snapshot(), ["same", "same"]);
        for i in 0..101 { history.record(&i.to_string()); }
        assert_eq!(history.snapshot().len(), 100);
        assert_eq!(history.snapshot()[0], "100");
    }

    #[test]
    fn navigation_freezes_snapshot_and_restores_draft() {
        let mut nav = HistoryNavigation::default();
        assert_eq!(nav.up("draft", || vec!["new".into(), "old".into()]), Some("new".into()));
        assert_eq!(nav.up("new", || panic!("snapshot must be reused")), Some("old".into()));
        assert_eq!(nav.up("old", || panic!()), Some("old".into()));
        assert_eq!(nav.down(), Some("draft".into()));
        assert_eq!(nav.up("draft", || vec![]), None);
        let mut empty = HistoryNavigation::default();
        assert_eq!(empty.up("draft", Vec::new), Some("draft".into()));
        assert_eq!(empty.down(), None);
        assert!(history_focused(1, false, true));
        assert!(!history_focused(3, false, true));
    }

    #[test]
    fn shortcuts_match_modifiers_and_location_context() {
        use Shortcut::*;
        for (key, primary, shift, alt, locations, expected) in [
            ("F1", false, true, false, false, Some(Menu)), ("F1", false, false, true, false, None),
            ("A", true, true, false, false, Some(Alias)), ("H", true, true, false, false, Some(Hotkey)),
            ("D", true, true, false, true, Some(Delete)), ("D", true, true, false, false, None),
            ("1", true, false, false, false, Some(All)), ("2", true, false, false, false, Some(Locations)),
            ("3", true, false, false, false, Some(Macros)), ("K", true, false, false, false, Some(Menu)),
            ("F", true, false, false, false, Some(Favorite)), ("L", true, false, false, false, Some(Catalogs)),
            ("E", true, false, false, false, Some(Selector)), ("E", true, false, false, true, Some(Edit)),
            ("N", true, false, false, true, Some(Add)), ("N", true, false, false, false, None),
            ("S", true, false, false, true, Some(Sync)), ("W", true, false, false, false, Some(Close)),
            ("F", true, true, false, false, None),
        ] { assert_eq!(shortcut(key, primary, shift, alt, locations), expected, "{key}"); }
        assert_eq!(cycle_tab(0, true), 2);
        assert_eq!(cycle_tab(2, false), 0);
    }
}
