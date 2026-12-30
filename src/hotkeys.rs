//! Java canonical chords and stateful matching. Reached through settings::hotkeys;
//! no lib.rs change required. Call evaluate for every physical snapshot, even
//! while dispatch is disabled, to avoid firing held keys when focus returns.
use std::collections::{BTreeMap, BTreeSet};
use std::sync::LazyLock;

use crate::storage::{StoreError, CommandSettings};

const MODIFIERS: [&str; 4] = ["CTRL", "ALT", "SHIFT", "SUPER"];
const NAMED: &[&str] = &[
    "SPACE", "TAB", "ENTER", "ESCAPE", "BACKSPACE", "DELETE", "INSERT", "HOME", "END",
    "PAGEUP", "PAGEDOWN", "UP", "DOWN", "LEFT", "RIGHT", "MINUS", "EQUAL", "LEFT_BRACKET",
    "RIGHT_BRACKET", "BACKSLASH", "SEMICOLON", "APOSTROPHE", "GRAVE_ACCENT", "COMMA", "PERIOD",
    "SLASH", "CAPS_LOCK", "SCROLL_LOCK", "NUM_LOCK", "PRINT_SCREEN", "PAUSE",
    "KP_0", "KP_1", "KP_2", "KP_3", "KP_4", "KP_5", "KP_6", "KP_7", "KP_8", "KP_9",
    "KP_DECIMAL", "KP_DIVIDE", "KP_MULTIPLY", "KP_SUBTRACT", "KP_ADD", "KP_ENTER", "KP_EQUAL",
];

fn invalid(message: impl Into<String>) -> StoreError { StoreError::Invalid(message.into()) }

pub fn normalize_chord(text: &str) -> Result<String, StoreError> {
    if text.encode_utf16().count() > 128 { return Err(invalid("Hotkey too long (maximum 128)")); }
    if text.trim().is_empty() { return Ok(String::new()); }
    let upper = text.to_uppercase();
    let parts: Vec<&str> = upper.split('+').map(|part| match part.trim() {
        "CONTROL" => "CTRL", "OPTION" => "ALT", "CMD" | "COMMAND" | "META" | "WIN" => "SUPER",
        "ESC" => "ESCAPE", "RETURN" => "ENTER", token => token,
    }).collect();
    if parts.iter().collect::<BTreeSet<_>>().len() != parts.len() {
        return Err(invalid("Duplicate hotkey component"));
    }
    let keys: Vec<_> = parts.iter().filter(|p| !MODIFIERS.contains(p)).collect();
    if keys.len() != 1 { return Err(invalid("Hotkey needs exactly one non-modifier key")); }
    let key = *keys[0];
    let function = key.strip_prefix('F').and_then(|v| v.parse::<u8>().ok())
        .is_some_and(|n| (1..=25).contains(&n) && key == format!("F{n}"));
    if !(key.len() == 1 && key.as_bytes()[0].is_ascii_alphanumeric()) && !NAMED.contains(&key) && !function {
        return Err(invalid(format!("Unknown hotkey key: {key}")));
    }
    let mut ordered: Vec<&str> = MODIFIERS.into_iter().filter(|m| parts.contains(m)).collect();
    ordered.push(key);
    Ok(ordered.join("+"))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum HotkeyContext { #[default] InGame, Gui, Any }
impl HotkeyContext {
    pub fn label(self) -> &'static str { match self { Self::InGame => "In-game", Self::Gui => "Menu", Self::Any => "Both" } }
    pub fn next(self) -> Self { match self { Self::InGame => Self::Gui, Self::Gui => Self::Any, Self::Any => Self::InGame } }
}
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum HotkeyAction { #[default] Press, Release, Both }
impl HotkeyAction {
    pub fn label(self) -> &'static str { match self { Self::Press => "Press", Self::Release => "Release", Self::Both => "Both" } }
    pub fn next(self) -> Self { match self { Self::Press => Self::Release, Self::Release => Self::Both, Self::Both => Self::Press } }
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HotkeySettings {
    pub context: HotkeyContext,
    pub activate_on: HotkeyAction,
    pub allow_extra_keys: bool,
    pub order_sensitive: bool,
    pub exclusive: bool,
    pub cancel: bool,
}
impl Default for HotkeySettings {
    fn default() -> Self {
        Self { context: HotkeyContext::InGame, activate_on: HotkeyAction::Press,
            allow_extra_keys: true, order_sensitive: false, exclusive: false, cancel: false }
    }
}
impl HotkeySettings {
    pub fn from_encoded(context: u8, action: u8, flags: u8) -> Result<Self, StoreError> {
        let context = match context { 0 => HotkeyContext::InGame, 1 => HotkeyContext::Gui, 2 => HotkeyContext::Any,
            _ => return Err(invalid("Unknown hotkey context ordinal")) };
        let activate_on = match action { 0 => HotkeyAction::Press, 1 => HotkeyAction::Release, 2 => HotkeyAction::Both,
            _ => return Err(invalid("Unknown hotkey action ordinal")) };
        if flags & !15 != 0 { return Err(invalid("Unknown hotkey flags")); }
        Ok(Self { context, activate_on, allow_extra_keys: flags & 1 != 0, order_sensitive: flags & 2 != 0,
            exclusive: flags & 4 != 0, cancel: flags & 8 != 0 })
    }
    pub fn encoded(self) -> [u8; 3] {
        [self.context as u8, self.activate_on as u8, u8::from(self.allow_extra_keys)
            | (u8::from(self.order_sensitive) << 1) | (u8::from(self.exclusive) << 2) | (u8::from(self.cancel) << 3)]
    }
    fn matches_context(self, in_gui: bool) -> bool {
        match self.context { HotkeyContext::InGame => !in_gui, HotkeyContext::Gui => in_gui, HotkeyContext::Any => true }
    }
}

/// SDK uses GLFW bits, not the latest Java target's SDL masks. Ignore lock bits.
pub fn modifier_names(bits: u32, mac: bool) -> Vec<&'static str> {
    [("CTRL", bits & 2 != 0 || (mac && bits & 8 != 0)), ("ALT", bits & 4 != 0),
        ("SHIFT", bits & 1 != 0), ("SUPER", !mac && bits & 8 != 0)]
        .into_iter().filter_map(|(name, down)| down.then_some(name)).collect()
}

pub fn modifier_bit(key: &str) -> u32 {
    let suffix = key.strip_prefix("key.keyboard.left.").or_else(|| key.strip_prefix("key.keyboard.right."));
    match suffix {
        Some("shift") => 1,
        Some("control") => 2,
        Some("alt") => 4,
        Some("win" | "super" | "gui" | "meta") => 8,
        _ => 0,
    }
}

/// PaletteShortcuts.displayChord: platform labels never change stored tokens.
pub fn display_chord(chord: &str, mac: bool) -> String {
    chord.split('+').map(|part| match part {
        "CTRL" if mac => "Cmd".to_owned(),
        "SUPER" if mac => "Cmd".to_owned(),
        "ALT" if mac => "Option".to_owned(),
        _ => part.split('_').map(|word| {
            let mut word = word.to_ascii_lowercase();
            if let Some(first) = word.get_mut(..1) { first.make_ascii_uppercase(); }
            word
        }).collect::<Vec<_>>().join(" "),
    }).collect::<Vec<_>>().join("+")
}

pub fn key_name(key: &str) -> Option<String> {
    if modifier_bit(key) != 0 { return None; }
    let raw = key.strip_prefix("key.keyboard.")?;
    if !raw.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'.') { return None; }
    let token = match raw {
        "page.up" => "PAGEUP".into(), "page.down" => "PAGEDOWN".into(),
        "keypad.period" | "keypad.decimal" => "KP_DECIMAL".into(),
        "keypad.equals" => "KP_EQUAL".into(),
        v if v.starts_with("keypad.") => format!("KP_{}", v[7..].to_uppercase()),
        v => v.replace('.', "_").to_uppercase(),
    };
    normalize_chord(&token).ok().filter(|s| !s.is_empty())
}

pub fn capture_chord(key: &str, bits: u32, mac: bool) -> Option<String> {
    let name = key_name(key)?;
    let mut parts = modifier_names(bits, mac);
    parts.push(&name);
    Some(parts.join("+"))
}

fn physical_name(token: &str) -> String {
    let name = match token {
        "PAGEUP" => "page.up".into(), "PAGEDOWN" => "page.down".into(),
        "KP_DECIMAL" => "keypad.decimal".into(),
        v if v.starts_with("KP_") => format!("keypad.{}", v[3..].to_lowercase()),
        v => v.to_lowercase().replace('_', "."),
    };
    format!("key.keyboard.{name}")
}

// Resolve vanilla names once, not on every tick and keyboard callback.
static POLLED_KEYS: LazyLock<Vec<(String, String)>> = LazyLock::new(|| {
    ('A'..='Z').chain('0'..='9').map(|c| c.to_string())
        .chain((1..=25).map(|n| format!("F{n}"))).chain(NAMED.iter().map(|s| (*s).to_owned()))
        .filter(|key| !matches!(key.as_str(), "CAPS_LOCK" | "NUM_LOCK" | "SCROLL_LOCK"))
        .map(|key| { let name = physical_name(&key); (key, name) }).collect()
});

/// All supported keys, not merely bound keys: exact-match rules need extras.
pub fn poll_pressed(host: &dyn mod_api::ClientHost, mac: bool) -> Vec<String> {
    snapshot(host, host.modifiers().bits, mac)
}

fn snapshot(host: &dyn mod_api::ClientHost, bits: u32, mac: bool) -> Vec<String> {
    let mut keys: Vec<String> = modifier_names(bits, mac).into_iter().map(str::to_owned).collect();
    for (token, name) in POLLED_KEYS.iter() {
        if host.is_key_down(name) || (token == "KP_DECIMAL" && host.is_key_down("key.keyboard.keypad.period"))
            || (token == "KP_EQUAL" && host.is_key_down("key.keyboard.keypad.equals")) {
            keys.push(token.clone());
        }
    }
    keys
}

/// Pre-hooks can precede physical state updates. The event key is newest even
/// when it's a modifier; releasing one side must not release the other side.
pub fn event_pressed(host: &dyn mod_api::ClientHost, key: &str, bits: u32, down: bool, mac: bool) -> Vec<String> {
    let bit = modifier_bit(key);
    let mut bits = bits;
    let mut event = key_name(key);
    if bit != 0 {
        let opposite = if key.starts_with("key.keyboard.left.") {
            key.replacen(".left.", ".right.", 1)
        } else { key.replacen(".right.", ".left.", 1) };
        if down {
            bits |= bit;
            event = modifier_names(bit, mac).first().map(|name| name.to_string());
        } else if !host.is_key_down(&opposite) {
            bits &= !bit;
        } else { bits |= bit; }
    }
    let mut keys = snapshot(host, bits, mac);
    if let Some(name) = event {
        keys.retain(|k| *k != name);
        if down { keys.push(name); }
    }
    keys
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Trigger { pub id: String, pub cancel: bool }

#[derive(Default)]
pub struct HotkeyMatcher {
    matched: BTreeMap<String, String>,
    press_order: Vec<String>,
}
impl HotkeyMatcher {
    /// Canonical snapshot, oldest retained keys first; append event key last.
    /// Gate with window_focused, capture-screen exclusion, GUI/world/overlay state.
    pub fn evaluate(&mut self, bindings: &CommandSettings, pressed: &[String], in_gui: bool, context_allowed: bool) -> Vec<Trigger> {
        self.press_order.retain(|key| pressed.contains(key));
        for key in pressed {
            if !self.press_order.contains(key) { self.press_order.push(key.clone()); }
        }
        let mut next = BTreeMap::new();
        let mut candidates = Vec::new();
        for (id, binding) in bindings.bindings() {
            if binding.chord.is_empty() { continue; }
            let options = binding.options;
            let mut held = self.press_order.iter();
            let mut count = 0;
            let active = binding.chord.split('+').all(|key| {
                count += 1;
                if options.order_sensitive { held.any(|k| k == key) }
                else { self.press_order.iter().any(|k| k == key) }
            }) && (options.allow_extra_keys || count == self.press_order.len());
            if active { next.insert(id.to_owned(), binding.chord.clone()); }
            if !context_allowed || !options.matches_context(in_gui) { continue; }
            // Reloading a different chord for the same command is not a release.
            let previous = self.matched.get(id) == Some(&binding.chord);
            let fire = match options.activate_on { HotkeyAction::Press => active && !previous,
                HotkeyAction::Release => !active && previous, HotkeyAction::Both => active != previous };
            if fire { candidates.push((id, binding.chord.split('+').collect::<Vec<_>>(), options)); }
        }
        self.matched = next;
        let exclusive = candidates.iter().any(|(_, _, o)| o.exclusive);
        candidates.iter().filter(|(_, keys, options)| {
            if !exclusive { return true; }
            if options.exclusive {
                !candidates.iter().any(|(_, other, _)| other.len() > keys.len() && keys.iter().all(|k| other.contains(k)))
            } else {
                !candidates.iter().any(|(_, other, opts)| opts.exclusive && other.len() >= keys.len())
            }
        }).map(|(id, _, options)| Trigger { id: (*id).to_owned(), cancel: options.cancel }).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::tests::MockFiles;

    #[test]
    fn canonical_capture_windows_and_mac() {
        assert_eq!(normalize_chord(" shift + control + return ").unwrap(), "CTRL+SHIFT+ENTER");
        assert_eq!(normalize_chord("win+kp_add").unwrap(), "SUPER+KP_ADD");
        for invalid in ["CTRL", "CTRL+CONTROL+A", "A+B", "F01", "F26", "CTRL++", "é"] {
            assert!(normalize_chord(invalid).is_err(), "{invalid}");
        }
        assert_eq!(capture_chord("key.keyboard.k", 8 | 1, true).as_deref(), Some("CTRL+SHIFT+K"));
        assert_eq!(capture_chord("key.keyboard.k", 8 | 2, true).as_deref(), Some("CTRL+K"));
        assert_eq!(capture_chord("key.keyboard.k", 8 | 2, false).as_deref(), Some("CTRL+SUPER+K"));
        assert_eq!(capture_chord("key.keyboard.keypad.period", 0, false).as_deref(), Some("KP_DECIMAL"));
        assert_eq!(capture_chord("key.keyboard.page.up", 0, false).as_deref(), Some("PAGEUP"));
        assert!(capture_chord("key.keyboard.left.shift", 1, false).is_none());
        for context in 0..=2 { for action in 0..=2 { for flags in 0..=15 {
            assert_eq!(HotkeySettings::from_encoded(context, action, flags).unwrap().encoded(), [context, action, flags]);
        } } }
        assert!(HotkeySettings::from_encoded(3, 0, 1).is_err());
        assert!(HotkeySettings::from_encoded(0, 3, 1).is_err());
        assert!(HotkeySettings::from_encoded(0, 0, 16).is_err());
    }

    #[test]
    fn sdk_polling_uses_physical_names_glfw_bits_and_excludes_locks() {
        struct InputHost;
        impl mod_api::Host for InputHost {}
        mod_api::impl_host_areas!(InputHost);
        impl mod_api::ClientHost for InputHost {}
        mod_api::impl_client_host_areas!(InputHost, except(screens, client_input));
        impl mod_api::prelude::ScreensClientHost for InputHost {
            fn is_key_down(&self, key: &str) -> bool {
                ["key.keyboard.k", "key.keyboard.keypad.period", "key.keyboard.caps.lock"].contains(&key)
            }
        }
        impl mod_api::prelude::ClientInputClientHost for InputHost {
            fn modifiers(&self) -> mod_api::ClientModifiers { mod_api::ClientModifiers::new(8 | 1 | 16) }
        }
        assert_eq!(poll_pressed(&InputHost, true), ["CTRL", "SHIFT", "K", "KP_DECIMAL"]);
        assert_eq!(poll_pressed(&InputHost, false), ["SHIFT", "SUPER", "K", "KP_DECIMAL"]);
        for key in NAMED.iter().copied().map(str::to_owned).chain((1..=25).map(|n| format!("F{n}"))) {
            assert_eq!(key_name(&physical_name(&key)), Some(key));
        }
    }

    #[test]
    fn gui_release_and_focus_gates_track_matches_without_firing() {
        let files = MockFiles::new();
        let mut bindings = CommandSettings::default();
        bindings.set_hotkey(&files, "menu", "K", HotkeySettings { context: HotkeyContext::Gui,
            activate_on: HotkeyAction::Release, ..Default::default() }).unwrap();
        let mut matcher = HotkeyMatcher::default();
        assert!(matcher.evaluate(&bindings, &["K".into()], true, true).is_empty());
        assert_eq!(matcher.evaluate(&bindings, &[], true, true)[0].id, "menu");
        assert!(matcher.evaluate(&bindings, &["K".into()], true, false).is_empty());
        assert!(matcher.evaluate(&bindings, &[], true, false).is_empty());
        assert!(matcher.evaluate(&bindings, &[], true, true).is_empty());
        matcher.evaluate(&bindings, &["K".into()], true, true);
        assert!(matcher.evaluate(&bindings, &[], false, true).is_empty());
    }

    #[test]
    fn platform_labels_and_physical_keys_do_not_change_storage_tokens() {
        assert_eq!(display_chord("CTRL+ALT+SHIFT+KP_ENTER", true), "Cmd+Option+Shift+Kp Enter");
        assert_eq!(display_chord("CTRL+ALT+SHIFT+SUPER+PAGEUP", false), "Ctrl+Alt+Shift+Super+Pageup");
        for side in ["left", "right"] {
            for (suffix, bit) in [("control", 2), ("shift", 1), ("alt", 4), ("win", 8), ("super", 8), ("gui", 8)] {
                let key = format!("key.keyboard.{side}.{suffix}");
                assert_eq!(modifier_bit(&key), bit);
                assert!(capture_chord(&key, bit, false).is_none());
            }
        }
        for bad in ["key.keyboard.unknown", "key.mouse.left", "key.keyboard.ctrl+k", "key.keyboard. k"] {
            assert!(key_name(bad).is_none());
        }
        assert_eq!(capture_chord("key.keyboard.keypad.equals", 8 | 48, false).as_deref(), Some("SUPER+KP_EQUAL"));
        assert_eq!(capture_chord("key.keyboard.keypad.equal", 8 | 2 | 48, true).as_deref(), Some("CTRL+KP_EQUAL"));
    }

    #[test]
    fn event_order_and_modifier_release_override_stale_physical_state() {
        struct Held(Vec<&'static str>);
        impl mod_api::Host for Held {}
        mod_api::impl_host_areas!(Held);
        impl mod_api::ClientHost for Held {}
        mod_api::impl_client_host_areas!(Held, except(screens));
        impl mod_api::prelude::ScreensClientHost for Held {
            fn is_key_down(&self, key: &str) -> bool { self.0.contains(&key) }
        }
        let ctrl = "key.keyboard.left.control";
        let k = "key.keyboard.k";
        let host = Held(vec![k, "key.keyboard.right.control"]);
        assert_eq!(event_pressed(&host, ctrl, 0, true, false), ["K", "CTRL"]);
        assert_eq!(event_pressed(&host, ctrl, 0, false, false), ["CTRL", "K"]);
        assert_eq!(event_pressed(&host, k, 2, false, false), ["CTRL"]);
        assert_eq!(event_pressed(&Held(vec![k]), ctrl, 2, false, false), ["K"]);
        assert_eq!(event_pressed(&Held(vec![]), "key.keyboard.left.win", 10, false, true), ["CTRL"]);
        assert_eq!(event_pressed(&Held(vec![]), "key.keyboard.right.super", 0, true, false), ["SUPER"]);
    }

    #[test]
    fn release_only_order_survives_poll_reordering_but_not_a_rebind() {
        let files = MockFiles::new();
        let mut bindings = CommandSettings::default();
        let options = HotkeySettings { context: HotkeyContext::Any, activate_on: HotkeyAction::Release,
            cancel: true, order_sensitive: true, allow_extra_keys: false, ..Default::default() };
        bindings.set_hotkey(&files, "ordered", "CTRL+SHIFT+G", options).unwrap();
        let mut matcher = HotkeyMatcher::default();
        let keys = |s: &str| s.split_whitespace().map(str::to_owned).collect::<Vec<_>>();
        for s in ["SHIFT", "CTRL SHIFT", "CTRL SHIFT G", "CTRL SHIFT", ""] {
            assert!(matcher.evaluate(&bindings, &keys(s), true, true).is_empty(), "{s}");
        }
        for s in ["CTRL", "SHIFT CTRL", "G SHIFT CTRL CTRL", "CTRL SHIFT G"] {
            assert!(matcher.evaluate(&bindings, &keys(s), false, true).is_empty(), "{s}");
        }
        assert_eq!(matcher.evaluate(&bindings, &keys("G SHIFT"), false, true),
            [Trigger { id: "ordered".into(), cancel: true }]);
        assert!(matcher.evaluate(&bindings, &[], false, true).is_empty());
        matcher.evaluate(&bindings, &keys("CTRL SHIFT G"), false, true);
        bindings.set_hotkey(&files, "ordered", "M", options).unwrap();
        assert!(matcher.evaluate(&bindings, &[], false, true).is_empty());
    }

    #[test]
    fn transitions_context_order_extras_and_exclusivity() {
        let files = MockFiles::new();
        let mut bindings = CommandSettings::default();
        bindings.set_hotkey(&files, "plain", "K", HotkeySettings::default()).unwrap();
        let options = HotkeySettings { activate_on: HotkeyAction::Both, exclusive: true, cancel: true,
            order_sensitive: true, ..HotkeySettings::default() };
        bindings.set_hotkey(&files, "combo", "CTRL+K", options).unwrap();
        let mut matcher = HotkeyMatcher::default();
        let keys = |s: &str| s.split_whitespace().map(str::to_owned).collect::<Vec<_>>();
        assert!(matcher.evaluate(&bindings, &keys("CTRL"), false, true).is_empty());
        assert_eq!(matcher.evaluate(&bindings, &keys("CTRL K W"), false, true), vec![Trigger { id: "combo".into(), cancel: true }]);
        assert!(matcher.evaluate(&bindings, &keys("CTRL K W"), false, true).is_empty());
        assert_eq!(matcher.evaluate(&bindings, &[], false, true)[0].id, "combo");
        assert_eq!(matcher.evaluate(&bindings, &keys("K"), false, true)[0].id, "plain");
        assert!(matcher.evaluate(&bindings, &keys("K CTRL"), false, true).is_empty());
        matcher.evaluate(&bindings, &[], false, false);
        assert!(matcher.evaluate(&bindings, &keys("CTRL K"), true, true).is_empty());
        assert!(matcher.evaluate(&bindings, &keys("CTRL K"), false, true).is_empty());
        matcher.evaluate(&bindings, &[], false, false);
        bindings.set_hotkey(&files, "combo", "CTRL+K", HotkeySettings { allow_extra_keys: false, ..options }).unwrap();
        assert_eq!(matcher.evaluate(&bindings, &keys("CTRL K W"), false, true)[0].id, "plain");
    }
}
