//! Horizon settings (Options > Mods page) mirroring the Kotlin properties-file
//! defaults: SpotlightSettings.kt (replaceCommandKey=false, animations=true) and
//! MusicPreferences.kt (endless=false). The registrar keeps the player's values;
//! the Kotlin `.properties` files stay readable/writable through `storage` for
//! migration and the in-mod settings screen.
//!
//! Deviation: gamma/FOV overrides (ExtendedOptions.kt) are dropped — no mixins
//! on Horizon (plan). Keys are lowercase per SettingSpec's key rules.
//!
//! Coordinator: register `specs()` from `Hooks::register` via
//! `r.register_setting(spec)`; lang entries for the label/tooltip translation
//! keys belong in assets (not owned by this wave).

use mod_api::{ClientHost, SettingSpec};

pub const REPLACE_COMMAND_KEY: &str = "replace_command_key";
pub const ANIMATIONS: &str = "animations";
pub const GRID_MODE: &str = "grid_mode";
pub const ENDLESS_MUSIC: &str = "endless_music";
pub const AUTO_RUN_ARGUMENT_FREE_MACROS: &str = "auto_run_argument_free_macros";
pub const RECOMMENDATIONS: &str = "recommendations";
pub const RETAIN_CLIPBOARD_HISTORY: &str = "retain_clipboard_history";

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
    ]
}

/// Typed reads: the player's choice, else the Kotlin default. None (setting not
/// registered) falls back to the same default, fail-safe.
pub fn replace_command_key(host: &dyn ClientHost) -> bool {
    host.setting_bool(REPLACE_COMMAND_KEY).unwrap_or(false)
}

pub fn animations(host: &dyn ClientHost) -> bool {
    host.setting_bool(ANIMATIONS).unwrap_or(true)
}

pub fn grid_mode(host: &dyn ClientHost) -> bool {
    host.setting_bool(GRID_MODE).unwrap_or(false)
}

pub fn endless_music(host: &dyn ClientHost) -> bool {
    host.setting_bool(ENDLESS_MUSIC).unwrap_or(false)
}

pub fn auto_run_argument_free_macros(host: &dyn ClientHost) -> bool {
    host.setting_bool(AUTO_RUN_ARGUMENT_FREE_MACROS).unwrap_or(false)
}

pub fn recommendations(host: &dyn ClientHost) -> bool {
    host.setting_bool(RECOMMENDATIONS).unwrap_or(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn specs_pass_registrar_checks_and_match_kotlin_defaults() {
        let specs = specs();
        assert_eq!(specs.len(), 7);
        for spec in &specs {
            assert_eq!(spec.check(), Ok(()), "{:?}", spec.key);
        }
        let mut keys: Vec<&str> = specs.iter().map(|s| s.key.as_str()).collect();
        keys.sort();
        keys.dedup();
        assert_eq!(keys.len(), 7);
        assert_eq!(specs[0].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[1].default_value(), mod_api::SettingValue::Toggle(true));
        assert_eq!(specs[2].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[3].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[4].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[5].default_value(), mod_api::SettingValue::Toggle(false));
        assert_eq!(specs[6].default_value(), mod_api::SettingValue::Toggle(true));
        assert_eq!(specs[6].read(Some("false")), mod_api::SettingValue::Toggle(false));
        // Round-trip through the registrar's kept-value format.
        for spec in &specs {
            let kept = spec.store(spec.default_value()).unwrap();
            assert_eq!(spec.read(Some(&kept)), spec.default_value());
        }
    }
}
