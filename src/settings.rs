//! Horizon settings (Options > Mods page) mirroring the Kotlin properties-file
//! defaults: SpotlightSettings.kt (replaceCommandKey=false, animations=true) and
//! MusicPreferences.kt (endless=false). The registrar keeps the player's values;
//! the Kotlin `.properties` files stay readable/writable through `storage` for
//! migration and the in-mod settings screen.
//!
//! Deviation: gamma/FOV overrides (ExtendedOptions.kt) are dropped — no mixins
//! on Horizon (plan). Keys are lowercase per SettingSpec's key rules.
//!
//! The SDK's Controls mapping accepts Shift, Ctrl and Alt only. Command
//! hotkeys are independent of Controls and also support Super.

use mod_api::{ClientHost, SettingSpec};

#[path = "hotkeys.rs"]
pub mod hotkeys;

pub const REPLACE_COMMAND_KEY: &str = "replace_command_key";
pub const ANIMATIONS: &str = "animations";
pub const GRID_MODE: &str = "grid_mode";
pub const ENDLESS_MUSIC: &str = "endless_music";
pub const AUTO_RUN_ARGUMENT_FREE_MACROS: &str = "auto_run_argument_free_macros";
pub const RECOMMENDATIONS: &str = "recommendations";
pub const RETAIN_CLIPBOARD_HISTORY: &str = "retain_clipboard_history";
pub const CLOSE_ON_OPEN_KEY: &str = "close_on_open_key";
pub const RETAIN_CHAT_HISTORY: &str = "retain_chat_history";
pub const SIDE_PREVIEW: &str = "side_preview";
pub const PALETTE_SIZE: &str = "palette_size";
pub const ANIMATION_SPEED: &str = "animation_speed";

/// Kotlin defaults: replaceCommandKey false, animations true, endless false.
pub fn specs() -> Vec<SettingSpec> {
    vec![
        SettingSpec::toggle(
            REPLACE_COMMAND_KEY,
            "spotlight.settings.replace_command_key",
            false,
        )
        .tooltip("spotlight.settings.replace_command_key.tooltip"),
        SettingSpec::toggle(ANIMATIONS, "spotlight.settings.animations", true)
            .tooltip("spotlight.settings.animations.tooltip"),
        SettingSpec::toggle(GRID_MODE, "spotlight.settings.grid_mode", false)
            .tooltip("spotlight.settings.grid_mode.tooltip"),
        SettingSpec::toggle(ENDLESS_MUSIC, "spotlight.settings.endless_music", false)
            .tooltip("spotlight.settings.endless_music.tooltip"),
        SettingSpec::toggle(AUTO_RUN_ARGUMENT_FREE_MACROS, "spotlight.settings.auto_run_macros", false)
            .tooltip("spotlight.settings.auto_run_macros.tooltip"),
        SettingSpec::toggle(RETAIN_CLIPBOARD_HISTORY, "spotlight.settings.retain_clipboard_history", false)
            .tooltip("spotlight.settings.retain_clipboard_history.tooltip"),
        SettingSpec::toggle(RECOMMENDATIONS, "spotlight.settings.recommendations", true)
            .tooltip("spotlight.settings.recommendations.tooltip"),
        SettingSpec::toggle(CLOSE_ON_OPEN_KEY, "spotlight.settings.close_on_open_key", true),
        SettingSpec::toggle(RETAIN_CHAT_HISTORY, "spotlight.settings.retain_chat_history", false),
        SettingSpec::toggle(SIDE_PREVIEW, "spotlight.settings.side_preview", false),
        SettingSpec::range(PALETTE_SIZE, "spotlight.settings.palette_size", 50.0, 200.0, 1.0, 100.0),
        SettingSpec::range(ANIMATION_SPEED, "spotlight.settings.animation_speed", 50.0, 200.0, 1.0, 100.0),
    ]
}

/// Setting reads are WorldOnly; menus and unregistered keys use the caller's default.
pub fn bool_value(host: &dyn ClientHost, key: &str, default: bool) -> bool {
    if host.local_player().is_none() {
        return default;
    }
    host.setting_bool(key).unwrap_or(default)
}

/// Typed reads: the player's choice, else the Kotlin default.
pub fn replace_command_key(host: &dyn ClientHost) -> bool {
    bool_value(host, REPLACE_COMMAND_KEY, false)
}

pub fn animations(host: &dyn ClientHost) -> bool {
    bool_value(host, ANIMATIONS, true)
}

pub fn grid_mode(host: &dyn ClientHost) -> bool {
    bool_value(host, GRID_MODE, false)
}

pub fn endless_music(host: &dyn ClientHost) -> bool {
    bool_value(host, ENDLESS_MUSIC, false)
}

pub fn auto_run_argument_free_macros(host: &dyn ClientHost) -> bool {
    bool_value(host, AUTO_RUN_ARGUMENT_FREE_MACROS, false)
}

pub fn recommendations(host: &dyn ClientHost) -> bool {
    bool_value(host, RECOMMENDATIONS, true)
}

pub fn close_on_open_key(host: &dyn ClientHost) -> bool {
    bool_value(host, CLOSE_ON_OPEN_KEY, true)
}

pub fn retain_chat_history(host: &dyn ClientHost) -> bool {
    bool_value(host, RETAIN_CHAT_HISTORY, false)
}

pub fn side_preview(host: &dyn ClientHost) -> bool {
    bool_value(host, SIDE_PREVIEW, false)
}

/// Like bool_value, never access WorldOnly settings from the title screen.
pub fn percent_value(host: &dyn ClientHost, key: &str) -> u16 {
    if host.local_player().is_none() { return 100; }
    host.setting_f64(key).filter(|v| v.is_finite() && (50.0..=200.0).contains(v))
        .map(|v| v.round() as u16).unwrap_or(100)
}

#[cfg(test)]
mod tests {
    use super::*;

    struct MenuHost;
    impl mod_api::Host for MenuHost {}
    mod_api::impl_host_areas!(MenuHost);
    impl ClientHost for MenuHost {}
    mod_api::impl_client_host_areas!(MenuHost, except(menus));
    impl mod_api::prelude::MenusClientHost for MenuHost {
        fn local_player(&self) -> Option<mod_api::PlayerRef> { None }
    }

    #[test]
    fn menu_reads_use_defaults_without_reading_settings() {
        let host = MenuHost;
        assert!(!replace_command_key(&host));
        assert!(animations(&host));
        assert!(!grid_mode(&host));
        assert!(!endless_music(&host));
        assert!(!auto_run_argument_free_macros(&host));
        assert!(recommendations(&host));
        assert!(!bool_value(&host, RETAIN_CLIPBOARD_HISTORY, false));
        assert!(close_on_open_key(&host));
        assert!(!retain_chat_history(&host));
        assert!(!side_preview(&host));
        assert_eq!(percent_value(&host, PALETTE_SIZE), 100);
        assert_eq!(percent_value(&host, ANIMATION_SPEED), 100);
        assert!(!bool_value(&host, "unknown", false));
        assert!(bool_value(&host, "unknown", true));
        let files = Box::leak(Box::new(crate::storage::tests::MockFiles::new()));
        let mut screen = crate::screens::SettingsScreen::new(files, Default::default());
        screen.sync_options(&host);
        assert!(screen.pending_writes.is_empty() && screen.pending_percent_writes.is_empty());
    }

    #[test]
    fn specs_pass_registrar_checks_and_match_kotlin_defaults() {
        let specs = specs();
        assert_eq!(specs.len(), 12);
        for spec in &specs {
            assert_eq!(spec.check(), Ok(()), "{:?}", spec.key);
        }
        let mut keys: Vec<&str> = specs.iter().map(|s| s.key.as_str()).collect();
        keys.sort();
        keys.dedup();
        assert_eq!(keys.len(), 12);
        assert_eq!(specs[0].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[1].default_value(), mod_api::SettingValue::Toggle(true));
        assert_eq!(specs[2].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[3].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[4].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[5].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[6].default_value(), mod_api::SettingValue::Toggle(true));
        assert_eq!(specs[6].read(Some("false")), mod_api::SettingValue::Toggle(false));
        for (key, default) in [(CLOSE_ON_OPEN_KEY, true), (RETAIN_CHAT_HISTORY, false), (SIDE_PREVIEW, false)] {
            let spec = specs.iter().find(|s| s.key == key).unwrap();
            assert_eq!(spec.default_value(), mod_api::SettingValue::Toggle(default));
        }
        for key in [PALETTE_SIZE, ANIMATION_SPEED] {
            let spec = specs.iter().find(|s| s.key == key).unwrap();
            for percent in [50, 100, 101, 200] {
                let value = spec.read(Some(&percent.to_string()));
                assert_eq!(spec.store(value).unwrap(), percent.to_string());
            }
        }
        // Round-trip through the registrar's kept-value format.
        for spec in &specs {
            let kept = spec.store(spec.default_value()).unwrap();
            assert_eq!(spec.read(Some(&kept)), spec.default_value());
        }
    }
}
