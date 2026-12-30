//! Coordinator glue: the view state machine (palette / games / 18 screens),
//! input + draw routing, pending drains, music/chat/heads hooks and the
//! clock + now-playing widgets. Screens and games stay pure; every host call
//! lives here. Input hooks get `&dyn ClientHost`; `&mut` intents are queued and
//! drained in `client_tick_post` (clipboard / setting writes are input-event-only
//! and drain inside the input hook that produced them — see screens/mod.rs).

use std::sync::mpsc::Receiver;

fn creative_give_quantity(quantity: u32, limit: u32) -> Result<(), String> {
    if quantity == 0 || quantity > limit {
        Err(format!("Creative give supports 1–{limit} items per request; nothing given"))
    } else {
        Ok(())
    }
}

#[cfg(test)]
#[test]
fn creative_give_rejects_truncation() {
    assert!(creative_give_quantity(1, 1).is_ok());
    assert!(creative_give_quantity(64, 64).is_ok());
    assert!(creative_give_quantity(65, 64).is_err());
    assert!(creative_give_quantity(0, 64).is_err());
    assert!(creative_give_quantity(1, 0).is_err());
}

use mod_api::{
    ClientHost, DrawContext, Flow, MusicEvent, ScreenCharTypedPreEvent,
    ScreenKeyPressedPreEvent, ScreenMouseButtonPressedPreEvent, ScreenMouseButtonReleasedPreEvent, ScreenMouseDraggedPreEvent, ScreenMouseScrolledPreEvent,
    ScreenRenderPostEvent, Text,
};

use crate::chat::{
    self, ChatEvent, ChatHistory, ChatKeys, KeyRing, ProfileFetcher, RouteCtx, Routed,
    SessionInfo,
};
use crate::games::{DinoGame, Game2048, SnakeGame, TetrisGame};
use crate::heads::RemoteHeads;
use crate::music::MusicPlayer;
use crate::screens::music_ui::{MusicOp, NowPlaying};
use crate::screens::tasks::{Stop, Task};
use crate::screens::{self, ScreenAction};
use crate::settings;
use crate::storage::SpotlightSettings;
use crate::world::Snapshot;
use crate::{commands, custom_commands, palette, permissions, toast};

pub const MOD_ID: &str = "spotlight";

// ---------------------------------------------------------------------------
// View state machine
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum GameKind {
    Snake,
    Tetris,
    Game2048,
    Dino,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum ScreenKind {
    About,
    Tasks,
    Notifications,
    Look,
    Locations,
    Settings,
    Banner,
    Vault,
    Kits,
    Chest,
    Heads,
    ServerHeads,
    Skull,
    Music,
    CurrentSong,
    Sounds,
    Macros,
    Themes,
    Enchants,
    Fill,
    Clone,
    Selector,
    CustomCommands,
    Chat,
    Emoji,
    Recipes,
    SmeltTime,
    TextEditor,
    Wiki,
    ClipboardHistory,
    Uuid,
    Ping,
    Mods,
    Quit,
    Diagnostics(commands::diagnostics::Tool),
    InventorySearch,
    LocalUtilities(screens::local_utilities::LocalUtilitiesTab),
}

impl ScreenKind {
    /// `ScreenAction::Open(id)` ids (see screens/mod.rs).
    fn from_id(id: &str) -> Option<Self> {
        if let Some(route) = commands::utility_screen(id) {
            return Some(match route {
                commands::UtilityScreen::Mods => Self::Mods,
                commands::UtilityScreen::Quit => Self::Quit,
                commands::UtilityScreen::Diagnostics(tool) => Self::Diagnostics(tool),
            });
        }
        if let Some(tab) = screens::local_utilities::LocalUtilitiesTab::from_command(id) {
            return Some(Self::LocalUtilities(tab));
        }
        Some(match id {
            "inventory_search" => Self::InventorySearch,
            "about" => Self::About,
            "tasks" => Self::Tasks,
            "notifications" => Self::Notifications,
            "look" => Self::Look,
            "locations" => Self::Locations,
            "settings" => Self::Settings,
            "banner" => Self::Banner,
            "vault" => Self::Vault,
            "kits" => Self::Kits,
            "chest" => Self::Chest,
            "heads" => Self::Heads,
            "skull" => Self::Skull,
            "music" => Self::Music,
            "current_song" => Self::CurrentSong,
            "sounds" => Self::Sounds,
            "macros" => Self::Macros,
            "themes" => Self::Themes,
            "enchants" => Self::Enchants,
            "fill" => Self::Fill,
            "clone" => Self::Clone,
            "selector" => Self::Selector,
            "custom_commands" => Self::CustomCommands,
            "chat" => Self::Chat,
            "emoji" => Self::Emoji,
            "recipes" => Self::Recipes,
            "smelt_time" => Self::SmeltTime,
            "text_editor" => Self::TextEditor,
            "wiki" => Self::Wiki,
            "clipboard_history" => Self::ClipboardHistory,
            "uuid" => Self::Uuid,
            "ping" => Self::Ping,
            _ => return None,
        })
    }
}

pub enum GameInstance {
    Snake(SnakeGame),
    Tetris(TetrisGame),
    Game2048(Game2048),
    Dino(DinoGame),
}

impl GameInstance {
    fn new(kind: GameKind) -> Self {
        match kind {
            GameKind::Snake => Self::Snake(SnakeGame::new()),
            GameKind::Tetris => Self::Tetris(TetrisGame::new()),
            GameKind::Game2048 => Self::Game2048(Game2048::new()),
            GameKind::Dino => Self::Dino(DinoGame::new()),
        }
    }
    fn key(&mut self, key: &str) -> bool {
        match self {
            Self::Snake(g) => g.key(key),
            Self::Tetris(g) => g.key(key),
            Self::Game2048(g) => g.key(key),
            Self::Dino(g) => g.key(key),
        }
    }
    fn tick(&mut self) -> bool {
        match self {
            Self::Snake(g) => g.tick(),
            Self::Tetris(g) => g.tick(),
            Self::Game2048(g) => g.tick(),
            Self::Dino(g) => g.tick(),
        }
    }
    fn status(&self) -> String {
        match self {
            Self::Snake(g) => g.status(),
            Self::Tetris(g) => g.status(),
            Self::Game2048(g) => g.status(),
            Self::Dino(g) => g.status(),
        }
    }
    fn over(&self) -> bool {
        match self {
            Self::Snake(g) => g.over(),
            Self::Tetris(g) => g.over(),
            Self::Game2048(g) => g.over(),
            Self::Dino(g) => g.over(),
        }
    }
    fn draw(&self, d: &mut dyn DrawContext, size: [f32; 2]) {
        match self {
            Self::Snake(g) => g.draw(d, size),
            Self::Tetris(g) => g.draw(d, size),
            Self::Game2048(g) => g.draw(d, size),
            Self::Dino(g) => g.draw(d, size),
        }
    }
}

pub enum ScreenInstance {
    About(screens::AboutScreen),
    Tasks(screens::TasksScreen),
    Notifications(screens::notifications::NotificationsScreen),
    Look(screens::LookScreen),
    Locations(screens::LocationsScreen),
    Settings(screens::SettingsScreen),
    Banner(screens::banner::BannerScreen),
    Vault(screens::vault::VaultScreen),
    Kits(screens::kits::KitsScreen),
    Chest(screens::chest::ChestScreen),
    Heads(screens::heads::HeadsScreen),
    Skull(screens::skull::SkullScreen),
    Music(screens::music_ui::MusicScreen),
    CurrentSong(screens::current_song::CurrentSongScreen),
    Sounds(screens::sounds::SoundScreen),
    Macros(screens::macros::MacrosScreen),
    Themes(screens::themes_ui::ThemesUiScreen),
    Enchants(screens::enchants::EnchantsScreen),
    Fill(screens::fill::FillScreen),
    Clone(screens::clone::CloneScreen),
    Selector(screens::selector::SelectorScreen),
    CustomCommands(screens::custom_commands::CustomCommandsScreen),
    Chat(screens::chat::ChatScreen),
    Emoji(screens::emoji::EmojiScreen),
    Recipes(screens::recipes::RecipesScreen),
    SmeltTime(screens::smelt_time::SmeltTimeScreen),
    Find(screens::find::FindScreen),
    TextEditor(screens::text_editor::TextEditorScreen),
    Wiki(screens::wiki::WikiScreen),
    ClipboardHistory(screens::clipboard_history::ClipboardHistoryScreen),
    TargetBlock(screens::target_block::TargetBlockScreen),
    Players(screens::players::PlayersScreen),
    Mods(commands::mods::ModsScreen),
    Quit(commands::quit::QuitScreen),
    Diagnostics(commands::diagnostics::DiagnosticsScreen),
    InventorySearch(screens::inventory_search::InventorySearchScreen),
    LocalUtilities(screens::local_utilities::LocalUtilitiesScreen),
    HotkeyCapture(screens::settings_ui::HotkeyCaptureScreen),
}

/// Forward the shared screen contract to whichever concrete screen is active.
macro_rules! each_screen {
    ($scr:expr, $s:ident => $body:expr) => {
        match $scr {
            ScreenInstance::About($s) => $body,
            ScreenInstance::Tasks($s) => $body,
            ScreenInstance::Notifications($s) => $body,
            ScreenInstance::Look($s) => $body,
            ScreenInstance::Locations($s) => $body,
            ScreenInstance::Settings($s) => $body,
            ScreenInstance::Banner($s) => $body,
            ScreenInstance::Vault($s) => $body,
            ScreenInstance::Kits($s) => $body,
            ScreenInstance::Chest($s) => $body,
            ScreenInstance::Heads($s) => $body,
            ScreenInstance::Skull($s) => $body,
            ScreenInstance::Music($s) => $body,
            ScreenInstance::CurrentSong($s) => $body,
            ScreenInstance::Sounds($s) => $body,
            ScreenInstance::Macros($s) => $body,
            ScreenInstance::Themes($s) => $body,
            ScreenInstance::Enchants($s) => $body,
            ScreenInstance::Fill($s) => $body,
            ScreenInstance::Clone($s) => $body,
            ScreenInstance::Selector($s) => $body,
            ScreenInstance::CustomCommands($s) => $body,
            ScreenInstance::Chat($s) => $body,
            ScreenInstance::Emoji($s) => $body,
            ScreenInstance::Recipes($s) => $body,
            ScreenInstance::SmeltTime($s) => $body,
            ScreenInstance::Find($s) => $body,
            ScreenInstance::TextEditor($s) => $body,
            ScreenInstance::Wiki($s) => $body,
            ScreenInstance::ClipboardHistory($s) => $body,
            ScreenInstance::TargetBlock($s) => $body,
            ScreenInstance::Players($s) => $body,
            ScreenInstance::Mods($s) => $body,
            ScreenInstance::Quit($s) => $body,
            ScreenInstance::Diagnostics($s) => $body,
            ScreenInstance::InventorySearch($s) => $body,
            ScreenInstance::LocalUtilities($s) => $body,
            ScreenInstance::HotkeyCapture($s) => $body,
        }
    };
}

macro_rules! input_screen {
    ($scr:expr, $s:ident => $body:expr) => {
        match $scr {
            ScreenInstance::Chat(_) => unreachable!(),
            ScreenInstance::About($s) => $body,
            ScreenInstance::Tasks($s) => $body,
            ScreenInstance::Notifications($s) => $body,
            ScreenInstance::Look($s) => $body,
            ScreenInstance::Locations($s) => $body,
            ScreenInstance::Settings($s) => $body,
            ScreenInstance::Banner($s) => $body,
            ScreenInstance::Vault($s) => $body,
            ScreenInstance::Kits($s) => $body,
            ScreenInstance::Chest($s) => $body,
            ScreenInstance::Heads($s) => $body,
            ScreenInstance::Skull($s) => $body,
            ScreenInstance::Music($s) => $body,
            ScreenInstance::CurrentSong($s) => $body,
            ScreenInstance::Sounds($s) => $body,
            ScreenInstance::Macros($s) => $body,
            ScreenInstance::Themes($s) => $body,
            ScreenInstance::Enchants($s) => $body,
            ScreenInstance::Fill($s) => $body,
            ScreenInstance::Clone($s) => $body,
            ScreenInstance::Selector($s) => $body,
            ScreenInstance::CustomCommands($s) => $body,
            ScreenInstance::Emoji($s) => $body,
            ScreenInstance::Recipes($s) => $body,
            ScreenInstance::SmeltTime($s) => $body,
            ScreenInstance::Find($s) => $body,
            ScreenInstance::TextEditor($s) => $body,
            ScreenInstance::Wiki($s) => $body,
            ScreenInstance::ClipboardHistory($s) => $body,
            ScreenInstance::TargetBlock($s) => $body,
            ScreenInstance::Players($s) => $body,
            ScreenInstance::Mods($s) => $body,
            ScreenInstance::Quit($s) => $body,
            ScreenInstance::Diagnostics($s) => $body,
            ScreenInstance::InventorySearch($s) => $body,
            ScreenInstance::LocalUtilities($s) => $body,
            ScreenInstance::HotkeyCapture($s) => $body,
        }
    };
}

trait IdleScreen { fn tick(&mut self) {} }
impl IdleScreen for commands::mods::ModsScreen {}
impl IdleScreen for commands::quit::QuitScreen {}
impl IdleScreen for commands::diagnostics::DiagnosticsScreen {}

impl ScreenInstance {
    fn key(&mut self, key: &str, modifiers: u32, history: &mut ChatHistory) -> ScreenAction {
        if let Self::Chat(s) = self { return s.key(key, history); }
        input_screen!(self, s => s.key(key, modifiers))
    }
    fn ch(&mut self, c: char, history: &ChatHistory) {
        if let Self::Chat(s) = self { s.ch(c, history); return; }
        input_screen!(self, s => s.ch(c))
    }
    fn click(&mut self, mouse: [f32; 2], size: [f32; 2], history: &mut ChatHistory) -> ScreenAction {
        if let Self::Chat(s) = self { return s.click(mouse, size, history); }
        input_screen!(self, s => s.click(mouse, size))
    }
    fn scroll(&mut self, delta: f64) {
        each_screen!(self, s => s.scroll(delta))
    }
    fn tick(&mut self) {
        each_screen!(self, s => s.tick())
    }
    fn draw(&mut self, d: &mut dyn DrawContext, size: [f32; 2], mouse: [f32; 2], now: u64) {
        each_screen!(self, s => s.draw(d, size, mouse, now))
    }
}

pub enum View {
    Palette,
    Game(GameInstance),
    Utility(ScreenInstance),
}

// ---------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------

pub struct State {
    pub overlay: bool,
    pub opening_key: Option<String>,
    pub suppress_open_char: bool,
    draw_size: Option<[f32; 2]>,
    pub view: View,
    recipe_parent: Option<screens::recipes::RecipesScreen>,
    music_parent: bool,
    drag_button: Option<i32>,
    pub palette: palette::Palette,
    pub animations: bool,
    pub intro_started: u64,
    pub theme: crate::themes::Theme,
    safe_mode: bool,
    recommendations: Vec<usize>,
    bundles: Vec<custom_commands::BundleInfo>,
    bundle_tick: u8,
    bundle_error: Option<String>,
    bundle_fingerprint: Option<custom_commands::BundleFingerprint>,
    pub toasts: toast::Toasts,
    /// Palette action queued for `client_tick_post` (`&mut` host).
    pub pending: Option<palette::Action>,
    /// Screen `Send` intents queued for `client_tick_post`.
    pending_sends: Vec<String>,
    pending_item_copies: Vec<String>,
    pending_open_chat: Option<String>,
    close_requested: bool,
    screen_requests: Vec<ScreenRequest>,
    hotkey_parent: Option<Box<View>>,
    command_settings: crate::storage::CommandSettings,
    hotkey_matcher: settings::hotkeys::HotkeyMatcher,
    retain_chat_history: bool,
    close_key: Option<String>,
    close_key_pristine: bool,
    release_action: Option<ScreenAction>,
    pub inventory_index: crate::inventory_index::SharedInventoryIndex,
    refresh_metadata: bool,
    refresh_music: bool,
    inventory_active: bool,
    vault_files: Option<&'static dyn mod_api::ConfigFiles>,
    archive_capture: screens::vault::ArchiveCapture,
    death_recorder: crate::utilities::LocalDeathRecorder<(u64, String)>,
    death_retry: u8,
    report_serial: u64,
    palette_scale: f32,
    hotkey_actions: Vec<palette::Action>,

    pub music: MusicPlayer,
    sound_previews: Vec<(u64, String, mod_api::SoundRef)>,
    next_sound_id: u64,
    pub heads: RemoteHeads,
    heads_cat: Option<String>,
    pub history: ChatHistory,
    clipboard_history: crate::clipboard::ClipboardHistory,
    pub keyring: KeyRing,
    pub fetcher: ProfileFetcher,
    chat_keys: Option<ChatKeys>,
    keygen_rx: Option<Receiver<ChatKeys>>,
    keygen_ephemeral: bool,
    session_id: u64,
    chat_scope: Option<(u128, String)>,
    pending_chat_send: bool,
    booted: bool,
    game_over_toasted: bool,
    search: Option<SearchTask>,
}

impl Default for State {
    fn default() -> Self {
        State {
            overlay: false,
            opening_key: None,
            suppress_open_char: false,
            draw_size: None,
            view: View::Palette,
            recipe_parent: None,
            music_parent: false,
            drag_button: None,
            palette: palette::Palette::new(),
            animations: true,
            intro_started: 0,
            theme: crate::themes::Theme::default(),
            safe_mode: false,
            recommendations: Vec::new(),
            bundles: Vec::new(),
            bundle_tick: 0,
            bundle_error: None,
            bundle_fingerprint: None,
            toasts: toast::Toasts::new(),
            pending: None,
            pending_sends: Vec::new(),
            pending_item_copies: Vec::new(),
            pending_open_chat: None,
            close_requested: false,
            screen_requests: Vec::new(),
            hotkey_parent: None,
            command_settings: crate::storage::CommandSettings::default(),
            hotkey_matcher: settings::hotkeys::HotkeyMatcher::default(),
            retain_chat_history: false,
            close_key: None,
            close_key_pristine: true,
            release_action: None,
            inventory_index: crate::inventory_index::InventoryIndex::shared(),
            refresh_metadata: false,
            refresh_music: true,
            inventory_active: false,
            vault_files: None,
            archive_capture: screens::vault::ArchiveCapture::default(),
            death_recorder: crate::utilities::LocalDeathRecorder::new(),
            death_retry: 0,
            report_serial: 0,
            palette_scale: 1.0,
            hotkey_actions: Vec::new(),
            music: MusicPlayer::new(),
            sound_previews: Vec::new(),
            next_sound_id: 0,
            heads: RemoteHeads::new(),
            heads_cat: None,
            history: ChatHistory::new(),
            clipboard_history: crate::clipboard::ClipboardHistory::default(),
            keyring: KeyRing::new(),
            fetcher: ProfileFetcher::new(),
            chat_keys: None,
            keygen_rx: None,
            keygen_ephemeral: false,
            session_id: 1,
            chat_scope: None,
            pending_chat_send: false,
            booted: false,
            game_over_toasted: false,
            search: None,
        }
    }
}

/// Drain outside STATE's RefCell borrow; SDK transitions can synchronously call hooks.
pub enum ScreenRequest {
    OpenPalette,
    DismissOverlay,
    OpenChat(String),
    OpenInventory {
        index: crate::inventory_index::SharedInventoryIndex,
        request: crate::inventory_index::OpenRequest,
    },
}

pub fn take_screen_requests(st: &mut State) -> Vec<ScreenRequest> {
    std::mem::take(&mut st.screen_requests)
}

/// Main calls this after releasing STATE. Inventory targets are revalidated immediately
/// before transitioning; no remembered source causes an interaction.
/// Ok(true): Spotlight was dismissed/replaced; call screen_closed under a new borrow.
/// Ok(false): Spotlight opened; preserve its already-constructed view and pending actions.
pub fn perform_screen_request(host: &mut dyn ClientHost, request: ScreenRequest) -> Result<bool, String> {
    match request {
        ScreenRequest::DismissOverlay => Ok(true),
        ScreenRequest::OpenPalette => {
            if host.mod_screen_open(MOD_ID) { Ok(false) } else { Err("Could not open Spotlight".into()) }
        }
        ScreenRequest::OpenChat(text) => {
            if host.local_player().is_none() { return Err("Join a world first".into()); }
            if host.mod_screen() == Some(MOD_ID) { host.mod_screen_close(MOD_ID); }
            host.open_chat(&text).map(|_| true)
        }
        ScreenRequest::OpenInventory { index, request } => {
            if host.local_player().is_none() { return Err("Join a world first".into()); }
            let source = index.borrow().resolve_open(host, &request).map_err(|e| e.to_string())?;
            match source {
                crate::inventory_index::LiveSource::Player => {
                    if host.mod_screen() == Some(MOD_ID) { host.mod_screen_close(MOD_ID); }
                    if host.open_inventory() { Ok(true) } else { Err("Live player inventory unavailable; close the current menu first".into()) }
                }
                crate::inventory_index::LiveSource::Container(_) => {
                    if host.mod_screen() == Some(MOD_ID) { host.mod_screen_close(MOD_ID); }
                    Ok(true)
                }
            }
        }
    }
}

pub fn screen_request_result(host: &dyn ClientHost, st: &mut State, result: Result<bool, String>) {
    match result {
        Ok(true) => screen_closed(st),
        Ok(false) => {},
        Err(error) => {
            st.hotkey_actions.clear();
            st.toasts.push("Spotlight", &error, host.millis());
        }
    }
}

/// Reloading hooks may only mark dirty. Read metadata on the next in-world tick.
pub fn request_item_metadata_refresh(st: &mut State) {
    st.refresh_metadata = true;
    st.refresh_music = true;
}

fn refresh_music_catalog(host: &dyn ClientHost, st: &mut State) {
    st.music.refresh_catalog(host);
    match &mut st.view {
        View::Utility(ScreenInstance::Music(screen)) => {
            screen.sync_catalog(st.music.tracks().to_vec());
            screen.sync(now_playing(&st.music), st.music.endless());
        }
        View::Utility(ScreenInstance::Sounds(screen)) => screen.sync_catalog(host.sound_events().into_iter().map(|id| id.to_string()).collect()),
        _ => {}
    }
    st.refresh_music = false;
}

pub fn refresh_item_metadata(host: &dyn ClientHost, st: &mut State) {
    if host.local_player().is_some() {
        st.palette.refresh_item_metadata(host);
        st.refresh_metadata = false;
    }
}

pub fn note_block_interaction(host: &dyn ClientHost, st: &mut State, position: [i32; 3]) {
    if host.local_player().is_some() {
        st.inventory_index.borrow_mut().note_block_interaction(host, position, crate::utilities::now_millis());
    }
}

pub fn cancel_inventory_interaction(st: &mut State) {
    st.inventory_index.borrow_mut().cancel_interaction();
}

fn reload_command_settings(host: &dyn ClientHost, st: &mut State) {
    match crate::storage::CommandSettings::load(config_files(host)) {
        Ok(settings) => st.command_settings = settings,
        Err(error) => st.toasts.push("Hotkeys", &format!("Bindings unavailable: {error}"), host.millis()),
    }
}

pub fn open_hotkey_capture(host: &dyn ClientHost, st: &mut State, id: String, title: String) {
    match screens::settings_ui::HotkeyCaptureScreen::new(config_files(host), id, title, cfg!(target_os = "macos")) {
        Ok(mut screen) => {
            screen.set_keybinds(host.all_keybinds());
            let parent = std::mem::replace(&mut st.view, View::Utility(ScreenInstance::HotkeyCapture(screen)));
            st.hotkey_parent = Some(Box::new(parent));
        }
        Err(error) => st.toasts.push("Hotkeys", &error.to_string(), host.millis()),
    }
}

/// Event-time matching supplements polling: fast press/release pairs must not disappear.
/// Call for every press/release, including non-owned GUIs, before regular input routing.
pub fn hotkey_input(host: &dyn ClientHost, st: &mut State, key: &str, modifiers: u32, pressed: bool, repeat: bool) -> bool {
    if !st.command_settings.bindings().any(|(_, binding)| !binding.chord.is_empty()) { return false; }
    let keys = settings::hotkeys::event_pressed(host, key, modifiers, pressed, cfg!(target_os = "macos"));
    evaluate_hotkeys(host, st, &keys, !repeat, true)
}

fn evaluate_hotkeys(host: &dyn ClientHost, st: &mut State, keys: &[String], enabled: bool, input_event: bool) -> bool {
    let gui = host.current_screen().is_some();
    let capture = owns_input(host, st) && (matches!(st.view, View::Utility(ScreenInstance::HotkeyCapture(_)))
        || matches!(&st.view, View::Utility(ScreenInstance::Settings(screen)) if screen.recording));
    let allowed = enabled && host.window_focused() && !capture && (gui || (host.local_player().is_some() && !st.overlay));
    let triggers = st.hotkey_matcher.evaluate(&st.command_settings, keys, gui, allowed);
    let mut cancel = false;
    for trigger in triggers {
        let name = trigger.id.strip_prefix("spotlight:").unwrap_or(&trigger.id);
        if let Some(index) = commands::catalog().iter().position(|def| def.name == name) {
            cancel |= trigger.cancel;
            if matches!(name, "copy_coordinates" | "copy_item_id") && input_event {
                queue_palette_action(host, st, palette::Action::Execute(index));
                if !owns_input(host, st) { st.pending = None; }
            } else {
                st.hotkey_actions.push(palette::Action::Execute(index));
            }
        } else if !st.safe_mode && let Some(index) = st.palette.custom.iter().position(|def| format!("server:{}", def.name) == trigger.id) {
            cancel |= trigger.cancel;
            st.hotkey_actions.push(palette::Action::Execute(commands::catalog().len() + index));
        }
    }
    if !st.hotkey_actions.is_empty() && !owns_input(host, st) && !st.screen_requests.iter().any(|r| matches!(r, ScreenRequest::OpenPalette)) {
        // Never replace or close a native GUI to dispatch a binding.
        let actions = std::mem::take(&mut st.hotkey_actions);
        open_palette(host, st, gui, None);
        st.hotkey_actions = actions;
        if !gui { st.screen_requests.push(ScreenRequest::OpenPalette); }
    }
    cancel
}

// The SDK exposes persistent files only in-world. Never acknowledge discarded writes.
struct MenuFiles;
static MENU_FILES: MenuFiles = MenuFiles;
impl mod_api::ConfigFiles for MenuFiles {
    fn read(&self, _: &mod_api::ConfigPath) -> Result<Vec<u8>, mod_api::ConfigFileError> { Err(mod_api::ConfigFileError::NoWorld) }
    fn write(&self, _: &mod_api::ConfigPath, _: &[u8]) -> Result<(), mod_api::ConfigFileError> { Err(mod_api::ConfigFileError::NoWorld) }
    fn list(&self, _: &mod_api::ConfigPath, _: Option<&str>, _: u32) -> Result<Vec<mod_api::ConfigEntry>, mod_api::ConfigFileError> { Err(mod_api::ConfigFileError::NoWorld) }
    fn stat(&self, _: &mod_api::ConfigPath) -> Result<Option<mod_api::ConfigStat>, mod_api::ConfigFileError> { Err(mod_api::ConfigFileError::NoWorld) }
    fn delete(&self, _: &mod_api::ConfigPath) -> Result<(), mod_api::ConfigFileError> { Err(mod_api::ConfigFileError::NoWorld) }
}

fn config_files(host: &dyn ClientHost) -> &'static dyn mod_api::ConfigFiles {
    if host.local_player().is_some() { host.config_files() } else { &MENU_FILES }
}

// Keep an existing config vault (including revision-only recovery) in its original root.
// A refused legacy path is expected: modern Horizon confines config to the mod's namespace.
fn vault_files(host: &dyn ClientHost) -> &'static dyn mod_api::ConfigFiles {
    if host.local_player().is_none() { return &MENU_FILES; }
    let legacy = host.config_files();
    if use_legacy_vault(legacy) { legacy } else { host.data_files() }
}

fn use_legacy_vault(files: &dyn mod_api::ConfigFiles) -> bool {
    let path = mod_api::ConfigPath::new(crate::storage::VAULT_FILE).expect("valid vault path");
    match files.stat(&path) {
        Err(mod_api::ConfigFileError::NotOwned) => false,
        Ok(None) | Err(mod_api::ConfigFileError::NotFound) => {
            !matches!(crate::storage::Vault::history(files), Ok(revisions) if revisions.is_empty())
        }
        // Never start a second store on a transient read failure.
        Ok(Some(_)) | Err(_) => true,
    }
}

pub fn owns_input(host: &dyn ClientHost, st: &State) -> bool {
    st.overlay || host.mod_screen() == Some(MOD_ID)
}

pub fn screen_closed(st: &mut State) {
    st.overlay = false;
    st.opening_key = None;
    st.suppress_open_char = false;
    st.draw_size = None;
    st.close_key = None;
    st.hotkey_parent = None;
    st.screen_requests.clear();
    st.release_action = None;
    st.hotkey_actions.clear();
    if let View::Utility(ScreenInstance::Settings(s)) = &mut st.view { s.cancel_drag(); }
    if let View::Utility(ScreenInstance::TextEditor(s)) = &mut st.view { s.release(); }
    st.drag_button = None;
    st.pending = None;
    st.pending_sends.clear();
    st.pending_item_copies.clear();
    st.pending_open_chat = None;
    st.pending_chat_send = false;
    st.close_requested = false;
    if matches!(st.view, View::Utility(ScreenInstance::InventorySearch(_) | ScreenInstance::LocalUtilities(_) | ScreenInstance::HotkeyCapture(_) | ScreenInstance::Diagnostics(_) | ScreenInstance::Quit(_) | ScreenInstance::Mods(_) | ScreenInstance::Vault(_) | ScreenInstance::Chest(_) | ScreenInstance::Kits(_) | ScreenInstance::Banner(_))) {
        st.view = View::Palette;
    }
    st.palette.cancel_search();
}

fn request_close(st: &mut State) {
    st.close_requested = true;
}

pub fn take_close(st: &mut State) -> bool {
    if !st.close_requested { return false; }
    let mod_screen = !st.overlay;
    screen_closed(st);
    mod_screen
}

pub fn open_palette(host: &dyn ClientHost, st: &mut State, overlay: bool, opening_key: Option<&str>) {
    screen_closed(st);
    st.overlay = overlay;
    st.opening_key = opening_key.map(str::to_owned);
    st.close_key = opening_key.map(str::to_owned);
    st.close_key_pristine = true;
    st.suppress_open_char = opening_key.is_some();
    st.view = View::Palette;
    st.recipe_parent = None;
    st.music_parent = false;
    st.palette.reset();
    st.palette_scale = settings::percent_value(host, settings::PALETTE_SIZE) as f32 / 100.0;
    st.intro_started = host.millis();
    if host.local_player().is_some() {
        if let Err(error) = st.palette.load_preferences(config_files(host)) {
            st.toasts.push("Spotlight", &format!("Preferences unavailable: {error}"), host.millis());
        }
        st.palette.load_items(host);
    } else {
        st.palette = palette::Palette::new();
        st.bundles.clear();
        st.recommendations.clear();
    }
}

fn input_size(st: &State, rect: [f32; 4]) -> [f32; 2] {
    let size = if st.overlay { st.draw_size.unwrap_or([rect[2], rect[3]]) } else { [rect[2], rect[3]] };
    if matches!(st.view, View::Palette) { size.map(|v| v / st.palette_scale) } else { size }
}

// ---------------------------------------------------------------------------
// Host reads / small helpers
// ---------------------------------------------------------------------------

fn player_rows(host: &dyn ClientHost) -> Vec<screens::players::PlayerRow> {
    host.client_session().client_tab_list().map(|t| t.entries.into_iter().map(|e| screens::players::PlayerRow { id: e.uuid, name: e.name, latency: e.latency }).collect()).unwrap_or_default()
}

fn selector_catalogs(host: &dyn ClientHost) -> screens::selector::SelectorCatalogs {
    let entity_types = host.entity_type_keys().into_iter().map(|key| {
        let id = key.id(host);
        (id.clone(), id)
    }).collect();
    let players = player_rows(host).into_iter().map(|p| (p.name.clone(), p.name)).collect();
    let predicates = host.registry_entries("minecraft:predicate").unwrap_or_default().into_iter().map(|id| {
        let id = id.to_string();
        (id.clone(), id)
    }).collect();
    let gamemodes = ["survival", "creative", "adventure", "spectator"].into_iter().map(|name| (name.to_owned(), name.to_owned())).collect();
    screens::selector::SelectorCatalogs { entity_types, gamemodes, predicates, players }
}

fn local_uuid(host: &dyn ClientHost) -> u128 {
    host.local_player().map(|p| p.uuid()).unwrap_or(0)
}

fn local_name(host: &dyn ClientHost) -> String {
    host.local_player()
        .and_then(|p| p.name(host))
        .unwrap_or_default()
}

/// Online players as `(uuid, name)` from the tab list (client-side read).
fn online(host: &dyn ClientHost) -> Vec<(u128, String)> {
    host.client_session()
        .client_tab_list()
        .map(|t| t.entries.into_iter().map(|e| (e.uuid, e.name)).collect())
        .unwrap_or_default()
}

fn server_label(host: &dyn ClientHost) -> String {
    host.client_session()
        .client_server()
        .and_then(|s| s.address.or(s.save_folder))
        .unwrap_or_else(|| "local".into())
}

/// Per-server scope for locations/macros (Kotlin keys stores by connection).
fn scope(host: &dyn ClientHost) -> String {
    server_label(host)
}

fn now_playing(music: &MusicPlayer) -> Option<NowPlaying> {
    music.now_playing().map(|t| NowPlaying {
        id: t.id.clone(),
        label: t.label(),
        title: t.title.clone(),
        artist: t.artist.clone(),
        paused: music.paused(),
    })
}

struct SearchTask {
    command: &'static str,
    id: String,
    dimension: String,
    player: u128,
    block: Option<crate::world::BlockSearch>,
    retry: u8,
}

fn valid_search_id(id: &str) -> bool {
    let (namespace, path) = id.split_once(':').unwrap_or(("minecraft", id));
    !namespace.is_empty() && !path.is_empty()
        && namespace.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_.-".contains(&b))
        && path.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_./-".contains(&b))
}

fn start_search(host: &dyn ClientHost, st: &mut State, snap: &Snapshot, command: &'static str, id: &str) {
    let Some(def) = commands::find(command) else { return };
    if let Some(reason) = commands::unavailable_reason(def, snap) {
        st.toasts.push(command, &reason, host.millis());
        return;
    }
    if !valid_search_id(id) {
        st.toasts.push(command, "Invalid registry ID", host.millis());
        return;
    }
    let (Some(dimension), Some(player), Some(_)) = (&snap.dimension, snap.uuid, snap.position) else {
        st.toasts.push(command, "World position unavailable", host.millis());
        return;
    };
    st.search = Some(SearchTask { command, id: id.to_string(), dimension: dimension.clone(), player, block: None, retry: 0 });
    st.toasts.push(command, "Searching loaded area; stop in Tasks", host.millis());
    st.view = View::Palette;
}

fn search_bounds(host: &dyn ClientHost, snap: &Snapshot) -> Option<([i32; 3], [i32; 3])> {
    let pos = crate::world::block_pos(snap.position?);
    let (min_y, height) = snap.build_height?;
    let max_y = min_y.checked_add(height)?;
    let radius = host.graphics_options().render_distance.clamp(2, 32);
    let x = pos[0].div_euclid(16);
    let z = pos[2].div_euclid(16);
    Some(([(x - radius).checked_mul(16)?, min_y, (z - radius).checked_mul(16)?],
          [(x + radius + 1).checked_mul(16)?, max_y, (z + radius + 1).checked_mul(16)?]))
}

fn tick_search(host: &dyn ClientHost, st: &mut State, snap: &Snapshot) {
    let Some(mut task) = st.search.take() else { return };
    let allowed = commands::find(task.command).is_some_and(|d| commands::unavailable_reason(d, snap).is_none());
    let level = host.local_player().and_then(|p| p.level(host));
    if !allowed || snap.uuid != Some(task.player) || snap.dimension.as_deref() != Some(&task.dimension) || level.is_none() {
        st.toasts.push(task.command, "Search stopped: world or access changed", host.millis());
        return;
    }
    if task.retry > 0 { task.retry -= 1; st.search = Some(task); return; }
    if snap.position.is_none() {
        st.toasts.push(task.command, "Search stopped: player position unavailable", host.millis());
        return;
    }
    let Some((min, max)) = search_bounds(host, snap) else {
        st.toasts.push(task.command, "Search stopped: world bounds unavailable", host.millis());
        return;
    };
    let level = level.unwrap();
    let origin = snap.position.unwrap();
    if task.command == "find_blocks" {
        if task.block.is_none() {
            task.block = crate::world::BlockSearch::new(&task.id, origin, min, max).ok();
        }
        let Some(search) = &mut task.block else {
            st.toasts.push(task.command, "Invalid search bounds", host.millis());
            return;
        };
        if search.advance_host(host, level, 4096) {
            if let Some((pos, distance)) = search.result() {
                st.toasts.push(task.command, &format!("{} at {}, {}, {}; {:.1} blocks", task.id, pos[0], pos[1], pos[2], distance.sqrt()), host.millis());
                return;
            }
            task.block = None;
            task.retry = 20;
        }
    } else {
        let found = crate::world::find_entities(host, level, &task.id, origin, min.map(|v| v as f64), max.map(|v| v as f64));
        match found {
            Some(found) if !found.is_empty() => {
                let (name, pos, distance) = &found[0];
                st.toasts.push(task.command, &format!("{} at {:.1}, {:.1}, {:.1}; {:.1} blocks ({} found)", name, pos[0], pos[1], pos[2], distance.sqrt(), found.len()), host.millis());
                return;
            }
            Some(_) => task.retry = 20,
            None => { st.toasts.push(task.command, "Entity search unavailable", host.millis()); return; }
        }
    }
    st.search = Some(task);
}

fn tasks_snapshot(heads: &RemoteHeads, search: Option<&SearchTask>) -> Vec<Task> {
    let mut out = Vec::new();
    if heads.pending() {
        out.push(Task {
            id: 1,
            title: "Head database".into(),
            detail: heads.status().to_string(),
        });
    }
    if let Some(search) = search {
        out.push(Task { id: 2, title: format!("{}: {}", search.command, search.id), detail: "Searching loaded area; retries until found".into() });
    }
    out
}

fn recommendation_names(enabled: bool, query: &str, equipment: bool, banner: bool, tasks: bool) -> Vec<&'static str> {
    if !enabled || !query.trim().is_empty() { return Vec::new(); }
    let mut names = Vec::new();
    if equipment { names.extend(["enchants", "unbreakable"]); }
    if banner { names.push("banner_editor"); }
    if tasks { names.push("tasks"); }
    names
}

fn update_recommendations(host: &dyn ClientHost, st: &mut State, snap: &Snapshot) {
    let held = host.local_player().and_then(|p| host.living(p.entity()))
        .and_then(|living| living.hand_item(host, mod_api::Hand::Main));
    let equipment = held.as_ref().is_some_and(|stack| {
        let item = mod_api::ItemResource::of(stack);
        ["minecraft:max_damage", "minecraft:equippable", "minecraft:enchantable"]
            .iter().any(|id| item.value(host, &mod_api::ComponentId::new(id).unwrap()).is_some())
    });
    let banner = held.as_ref().is_some_and(|stack| {
        let id = stack.item().id(host);
        id == "minecraft:shield" || id.strip_prefix("minecraft:").is_some_and(|name| name.ends_with("_banner"))
    });
    let names = recommendation_names(settings::recommendations(host) && st.palette.is_root(), &st.palette.query, equipment, banner,
        st.heads.pending() || st.search.is_some());
    let recommended: Vec<usize> = commands::catalog().iter().enumerate()
        .filter_map(|(i, def)| names.contains(&def.name).then_some(i)).collect();
    if st.recommendations != recommended {
        st.palette.refresh();
        st.recommendations = recommended;
    }
    if st.recommendations.is_empty() { return; }
    let previous = st.palette.results.clone();
    let custom = &st.palette.custom;
    st.palette.results.sort_by_key(|&idx| {
        let blocked = if let Some(def) = commands::catalog().get(idx) {
            commands::unavailable_reason(def, snap).is_some()
        } else if let Some(def) = custom.get(idx - commands::catalog().len()) {
            let access = permissions::Access { menu_safe: def.menu_safe, min_permission: def.permission, gamemode: None };
            let ctx = permissions::Ctx { in_menu: !snap.in_world, permission_granted: permissions::permission_granted(def.permission, snap.permission_level), gamemode: snap.gamemode };
            permissions::access_reason(access, &ctx).is_some()
        } else { true };
        (blocked, !st.recommendations.contains(&idx))
    });
    if st.palette.results != previous {
        st.palette.selected = 0;
        st.palette.scroll = 0;
    }
}

// ---------------------------------------------------------------------------
// Opening views
// ---------------------------------------------------------------------------

fn settings_screen(host: &dyn ClientHost, files: &'static dyn mod_api::ConfigFiles) -> screens::SettingsScreen {
    let initial = SpotlightSettings {
        replace_command_key: settings::replace_command_key(host),
        animations: settings::animations(host),
        grid_mode: settings::grid_mode(host),
        auto_run_argument_free_macros: settings::auto_run_argument_free_macros(host),
        retain_clipboard_history: settings::bool_value(host, settings::RETAIN_CLIPBOARD_HISTORY, false),
        recommendations: settings::recommendations(host),
    };
    let mut screen = screens::SettingsScreen::new(files, initial);
    screen.sync_options(host);
    screen
}

fn build_screen(kind: ScreenKind, host: &dyn ClientHost, st: &State) -> ScreenInstance {
    let files = match kind {
        ScreenKind::Vault | ScreenKind::Chest | ScreenKind::Kits => st.vault_files.unwrap_or_else(|| vault_files(host)),
        _ => config_files(host),
    };
    let snap = Snapshot::read(host);
    match kind {
        ScreenKind::Mods => ScreenInstance::Mods(commands::mods::ModsScreen::new(commands::mods::loaded_mods(host.loaded_mod_ids(), &host.mods()))),
        ScreenKind::Quit => ScreenInstance::Quit(commands::quit::QuitScreen::new()),
        ScreenKind::Diagnostics(tool) => {
            let data = diagnostic_data(host, tool, "", &diagnostic_metrics(st));
            ScreenInstance::Diagnostics(commands::diagnostics::DiagnosticsScreen::new(tool, data))
        }
        ScreenKind::InventorySearch => ScreenInstance::InventorySearch(screens::inventory_search::InventorySearchScreen::new(st.inventory_index.clone(), "")),
        ScreenKind::LocalUtilities(tab) => {
            let mut screen = screens::local_utilities::LocalUtilitiesScreen::new(files, local_utility_scope(host), tab, &snap);
            if snap.in_world {
                if let Ok(locations) = crate::storage::Locations::load(files) { screen.set_locations(locations.records); }
            }
            screen.set_pending_deaths(st.death_recorder.pending_count());
            screen.drain_host_input(host);
            ScreenInstance::LocalUtilities(screen)
        }
        ScreenKind::Uuid | ScreenKind::Ping => ScreenInstance::Players(screens::players::PlayersScreen::new(kind == ScreenKind::Ping, player_rows(host), host.client_session().client_latency())),
        ScreenKind::Chat => ScreenInstance::Chat(screens::chat::ChatScreen::new(&st.history)),
        ScreenKind::About => ScreenInstance::About(screens::AboutScreen::new()),
        ScreenKind::Emoji => ScreenInstance::Emoji(screens::emoji::EmojiScreen::new(false)),
        ScreenKind::TextEditor => ScreenInstance::TextEditor(screens::text_editor::TextEditorScreen::new()),
        ScreenKind::Wiki => ScreenInstance::Wiki(screens::wiki::WikiScreen::new()),
        ScreenKind::ClipboardHistory => ScreenInstance::ClipboardHistory(screens::clipboard_history::ClipboardHistoryScreen::new(&crate::clipboard::ClipboardHistory::default(), false)),
        ScreenKind::Recipes => ScreenInstance::Recipes(screens::recipes::RecipesScreen::new(host)),
        ScreenKind::SmeltTime => ScreenInstance::SmeltTime(screens::smelt_time::SmeltTimeScreen::new()),
        ScreenKind::Tasks => ScreenInstance::Tasks(screens::TasksScreen::new(Vec::new())),
        ScreenKind::Notifications => ScreenInstance::Notifications(screens::notifications::NotificationsScreen::new(Vec::new())),
        ScreenKind::Look => ScreenInstance::Look(screens::LookScreen::new(&snap)),
        ScreenKind::Locations => {
            ScreenInstance::Locations(screens::LocationsScreen::new(files, scope(host), &snap))
        }
        ScreenKind::Settings => {
            let mut screen = settings_screen(host, files);
            screen.set_keybinds(host.all_keybinds());
            if let Some((key, modifiers)) = host.mod_key(MOD_ID, "palette") {
                screen.set_binding_label(&key, modifiers.bits);
            }
            ScreenInstance::Settings(screen)
        }
        ScreenKind::Banner => ScreenInstance::Banner(screens::banner::BannerScreen::new(files, &snap)),
        ScreenKind::Vault => ScreenInstance::Vault(screens::vault::VaultScreen::archive(files, &snap)),
        ScreenKind::Kits => ScreenInstance::Kits(screens::kits::KitsScreen::new(files, &snap)),
        ScreenKind::Chest => ScreenInstance::Chest(screens::chest::ChestScreen::templates(files, &snap)),
        ScreenKind::Heads => ScreenInstance::Heads(screens::heads::HeadsScreen::new(
            Vec::new(),
            String::new(),
        )),
        ScreenKind::ServerHeads => ScreenInstance::Heads(screens::heads::HeadsScreen::new_server(crate::heads::server_heads(host))),
        ScreenKind::Skull => ScreenInstance::Skull(screens::skull::SkullScreen::new()),
        ScreenKind::CurrentSong => ScreenInstance::CurrentSong(screens::current_song::CurrentSongScreen::new(None)),
        ScreenKind::Sounds => ScreenInstance::Sounds(screens::sounds::SoundScreen::new(host.sound_events().iter().map(ToString::to_string).collect())),
        ScreenKind::Music => ScreenInstance::Music(screens::music_ui::MusicScreen::new(
            crate::music::catalog(),
            None,
            false,
        )),
        ScreenKind::Macros => {
            let mut screen = screens::macros::MacrosScreen::new_with_auto_run(
                files,
                scope(host),
                &snap,
                Some(local_name(host)).filter(|n| !n.is_empty()),
                settings::auto_run_argument_free_macros(host),
            );
            screen.set_item_catalog(host.item_ids().into_iter().map(|id| id.to_string()).collect());
            screen.set_catalogs(
                host.registry_entries("minecraft:block").map(|ids| ids.into_iter().map(|id| id.to_string()).collect()),
                host.registry_entries("minecraft:entity_type").map(|ids| ids.into_iter().map(|id| id.to_string()).collect()),
            );
            screen.set_online_players(host.client_session().client_tab_list().map(|t| t.entries.into_iter().map(|e| e.name).collect()));
            ScreenInstance::Macros(screen)
        },
        ScreenKind::Themes => {
            let (name, theme) = screens::themes_ui::ThemesUiScreen::current(files);
            ScreenInstance::Themes(screens::themes_ui::ThemesUiScreen::new(files, name, theme))
        }
        ScreenKind::Enchants => ScreenInstance::Enchants(screens::enchants::EnchantsScreen::new(&snap, host.enchantments())),
        ScreenKind::Fill => ScreenInstance::Fill(screens::fill::FillScreen::new(&snap)),
        ScreenKind::Clone => ScreenInstance::Clone(screens::clone::CloneScreen::new(&snap)),
        ScreenKind::Selector => {
            let mut selector = screens::selector::SelectorScreen::new("@e");
            selector.update_catalogs(selector_catalogs(host));
            ScreenInstance::Selector(selector)
        },
        ScreenKind::CustomCommands => ScreenInstance::CustomCommands(screens::custom_commands::CustomCommandsScreen::new(Vec::new())),
    }
}

fn open_screen(st: &mut State, kind: ScreenKind, host: &dyn ClientHost) {
    if st.safe_mode && matches!(kind, ScreenKind::Macros | ScreenKind::CustomCommands | ScreenKind::Themes) {
        st.toasts.push("Safe mode", "Custom commands, macros and theme editing are disabled", host.millis());
        return;
    }
    if host.local_player().is_none() && !matches!(kind,
        ScreenKind::About | ScreenKind::Tasks | ScreenKind::Notifications | ScreenKind::Settings |
        ScreenKind::TextEditor | ScreenKind::Wiki | ScreenKind::ClipboardHistory | ScreenKind::Emoji |
        ScreenKind::Music | ScreenKind::CurrentSong | ScreenKind::Sounds | ScreenKind::Themes |
        ScreenKind::CustomCommands | ScreenKind::Mods | ScreenKind::Quit |
        ScreenKind::Diagnostics(commands::diagnostics::Tool::Performance | commands::diagnostics::Tool::Diagnostics | commands::diagnostics::Tool::Report) |
        ScreenKind::LocalUtilities(screens::local_utilities::LocalUtilitiesTab::Screenshots | screens::local_utilities::LocalUtilitiesTab::Calculators)) {
        st.toasts.push("Spotlight", "Join a world first; this screen needs world services", host.millis());
        return;
    }
    if matches!(kind, ScreenKind::Music | ScreenKind::CurrentSong | ScreenKind::Sounds) {
        refresh_music_catalog(host, st);
    }
    let mut inst = if kind == ScreenKind::ClipboardHistory {
        let enabled = settings::bool_value(host, settings::RETAIN_CLIPBOARD_HISTORY, false);
        st.clipboard_history.load(config_files(host), enabled);
        ScreenInstance::ClipboardHistory(screens::clipboard_history::ClipboardHistoryScreen::new(&st.clipboard_history, enabled))
    } else { build_screen(kind, host, st) };
    // Feed snapshot-driven screens from the owning state on open.
    match &mut inst {
        ScreenInstance::Vault(_) => st.archive_capture.resume(),
        ScreenInstance::Fill(screen) => screen.sync_host(host),
        ScreenInstance::Heads(s) => {
            s.sync(st.heads.heads(None), st.heads.status().to_string());
        }
        ScreenInstance::Music(s) => {
            s.sync_catalog(st.music.tracks().to_vec());
            s.sync(now_playing(&st.music), st.music.endless());
        }
        ScreenInstance::CurrentSong(s) => s.sync(now_playing(&st.music)),
        ScreenInstance::Tasks(s) => s.refresh(tasks_snapshot(&st.heads, st.search.as_ref())),
        ScreenInstance::Notifications(s) => s.refresh(st.toasts.history().cloned().collect()),
        ScreenInstance::CustomCommands(s) => s.refresh(st.bundles.clone()),
        _ => {}
    }
    st.view = View::Utility(inst);
    st.game_over_toasted = false;
}

fn open_target_block(host: &dyn ClientHost, st: &mut State) -> bool {
    let result = (|| {
        let level = host.local_player().and_then(|p| p.level(host)).ok_or("Join a world first")?;
        let hit = host.raycast(256.0).ok_or("No block target in loaded chunks within 256 blocks")?;
        let pos = [hit.block_x, hit.block_y, hit.block_z];
        if !level.is_loaded(host, pos) { return Err("No block target in loaded chunks within 256 blocks"); }
        let state = level.block_state(host, pos).and_then(|s| host.block_state_string(s)).ok_or("Target block state unavailable")?;
        let eye = host.camera_entity().and_then(|e| e.eye_position(host));
        let sky = level.brightness(host, mod_api::LightLayer::Sky, pos);
        let block = level.brightness(host, mod_api::LightLayer::Block, pos);
        let light = sky.zip(block).map(|(a, b)| a.max(b));
        Ok(screens::target_block::TargetBlockScreen::new(pos, &state, eye, level.biome_at(host, pos), light))
    })();
    match result {
        Ok(mut screen) => {
            screen.sync_host(host);
            st.view = View::Utility(ScreenInstance::TargetBlock(screen));
            true
        }
        Err(reason) => { st.toasts.push("targeted_block", reason, host.millis()); false }
    }
}

fn open_game(st: &mut State, kind: GameKind) {
    st.view = View::Game(GameInstance::new(kind));
    st.game_over_toasted = false;
}

/// What a palette command opens. Instances are built later with host reads.
enum Open {
    Game(GameKind),
    Utility(ScreenKind),
}

/// Palette command → view; access gates run before opening.

fn command_open(name: &str) -> Option<Open> {
    Some(match name {
        "uuid" => Open::Utility(ScreenKind::Uuid),
        "ping" => Open::Utility(ScreenKind::Ping),
        "snake" => Open::Game(GameKind::Snake),
        "tetris" => Open::Game(GameKind::Tetris),
        "2048" => Open::Game(GameKind::Game2048),
        "dino" => Open::Game(GameKind::Dino),
        "about" => Open::Utility(ScreenKind::About),
        "emoji" => Open::Utility(ScreenKind::Emoji),
        "text_editor" => Open::Utility(ScreenKind::TextEditor),
        "recipes" => Open::Utility(ScreenKind::Recipes),
        "smelt_time" => Open::Utility(ScreenKind::SmeltTime),
        "wiki" => Open::Utility(ScreenKind::Wiki),
        "clipboard_history" => Open::Utility(ScreenKind::ClipboardHistory),
        "chat" => Open::Utility(ScreenKind::Chat),
        "tasks" => Open::Utility(ScreenKind::Tasks),
        "notifications" => Open::Utility(ScreenKind::Notifications),
        "look" => Open::Utility(ScreenKind::Look),
        "settings" => Open::Utility(ScreenKind::Settings),
        "macros" => Open::Utility(ScreenKind::Macros),
        "item_archive" => Open::Utility(ScreenKind::Vault),
        "custom_commands" => Open::Utility(ScreenKind::CustomCommands),
        "banner_editor" => Open::Utility(ScreenKind::Banner),
        "kits" => Open::Utility(ScreenKind::Kits),
        "client_chest" => Open::Utility(ScreenKind::Chest),
        "head_database" => Open::Utility(ScreenKind::Heads),
        "server_heads" => Open::Utility(ScreenKind::ServerHeads),
        "player_skull" => Open::Utility(ScreenKind::Skull),
        "music_player" => Open::Utility(ScreenKind::Music),
        "current_song" => Open::Utility(ScreenKind::CurrentSong),
        "sound_manager" => Open::Utility(ScreenKind::Sounds),
        "themes" => Open::Utility(ScreenKind::Themes),
        "enchants" => Open::Utility(ScreenKind::Enchants),
        "fill" => Open::Utility(ScreenKind::Fill),
        "clone" => Open::Utility(ScreenKind::Clone),
        "sync_locations" => Open::Utility(ScreenKind::Locations),
        _ => Open::Utility(ScreenKind::from_id(name)?),
    })
}

fn open(st: &mut State, target: Open, host: &dyn ClientHost) {
    match target {
        Open::Game(k) => open_game(st, k),
        Open::Utility(k) => open_screen(st, k, host),
    }
}

// ---------------------------------------------------------------------------
// ScreenAction handling
// ---------------------------------------------------------------------------

fn apply_screen_action(host: &dyn ClientHost, st: &mut State, action: ScreenAction) {
    match action {
        ScreenAction::None => {}
        ScreenAction::Toast(t) => st.toasts.push("Spotlight", &t, host.millis()),
        ScreenAction::Send(cmd) if matches!(st.view, View::Utility(ScreenInstance::Banner(_) | ScreenInstance::Chest(_) | ScreenInstance::Vault(_))) => st.pending_item_copies.push(cmd),
        ScreenAction::Send(_) if st.safe_mode && matches!(st.view, View::Utility(ScreenInstance::Macros(_))) => {
            st.toasts.push("Safe mode", "Macros are disabled", host.millis());
        }
        ScreenAction::Send(cmd) => st.pending_sends.push(cmd),
        ScreenAction::OpenChat(p) => st.pending_open_chat = Some(p),
        ScreenAction::Open("chat_send") => st.pending_chat_send = true,
        ScreenAction::Open("targeted_block") => { open_target_block(host, st); }
        ScreenAction::Open("enchantment_compatibility") => {
            if host.local_player().is_none() { return; }
            let target = match &st.view {
                View::Utility(ScreenInstance::Recipes(screen)) => match screen.selected_output() {
                    Some(stack) => Some(stack),
                    None => {
                        st.toasts.push("Compatibility", "Recipe output unavailable; no held-item substitution", host.millis());
                        return;
                    }
                },
                _ => None,
            };
            if let View::Utility(ScreenInstance::Recipes(parent)) = std::mem::replace(&mut st.view, View::Palette) {
                st.recipe_parent = Some(parent);
            }
            st.view = View::Utility(ScreenInstance::Enchants(screens::enchants::EnchantsScreen::compatibility(target)));
        }
        ScreenAction::Open(id) => {
            if id == "enchants" {
                if let Some(reason) = commands::find("enchants").and_then(|def| commands::unavailable_reason(def, &Snapshot::read(host))) {
                    st.toasts.push("enchants", &reason, host.millis());
                    return;
                }
            }
            if let Some(kind) = ScreenKind::from_id(id) {
                st.music_parent = kind == ScreenKind::Music && matches!(st.view, View::Utility(ScreenInstance::CurrentSong(_)));
                if matches!(kind, ScreenKind::Banner | ScreenKind::Enchants) && matches!(st.view, View::Utility(ScreenInstance::Recipes(_))) {
                    if let View::Utility(ScreenInstance::Recipes(parent)) = std::mem::replace(&mut st.view, View::Palette) {
                        st.recipe_parent = Some(parent);
                    }
                } else {
                    st.recipe_parent = None;
                }
                open_screen(st, kind, host);
            }
        }
        ScreenAction::Back => {
            if matches!(st.view, View::Utility(ScreenInstance::HotkeyCapture(_))) {
                reload_command_settings(host, st);
                if let Some(parent) = st.hotkey_parent.take() { st.view = *parent; return; }
            }
            if st.music_parent && matches!(st.view, View::Utility(ScreenInstance::Music(_))) {
                st.music_parent = false;
                open_screen(st, ScreenKind::CurrentSong, host);
                return;
            }
            st.music_parent = false;
            if matches!(st.view, View::Utility(ScreenInstance::Banner(_) | ScreenInstance::Enchants(_))) {
                if let Some(parent) = st.recipe_parent.take() {
                    st.view = View::Utility(ScreenInstance::Recipes(parent));
                    return;
                }
            }
            st.recipe_parent = None;
            st.view = View::Palette;
            st.palette.reset();
            st.palette.grid_mode = settings::grid_mode(host);
            st.palette.theme = session_theme(host, st.safe_mode);
        }
        ScreenAction::Close => {
            st.recipe_parent = None;
            st.music_parent = false;
            st.close_requested = true;
            st.view = View::Palette;
        }
    }
}

/// Input-event-only writes (clipboard / settings / music ops) drain here, inside
/// the hook that produced them. `&mut` host intents are queued for the tick.
/// Intents are taken out of the screen first so the `st` borrow is released
/// before any host / state call.
fn emoji_clipboard_result(text: &str, write: impl FnOnce(&str) -> bool) -> Result<(), &'static str> {
    if write(text) { Ok(()) } else { Err("Clipboard unavailable; emoji not copied") }
}

fn copy_spotlight(host: &dyn ClientHost, st: &mut State, text: &str) -> bool {
    if !host.set_clipboard_text(text) { return false; }
    let enabled = settings::bool_value(host, settings::RETAIN_CLIPBOARD_HISTORY, false);
    let time = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis().min(u64::MAX as u128) as u64).unwrap_or(0);
    st.clipboard_history.add(config_files(host), enabled, text, time);
    if let View::Utility(ScreenInstance::ClipboardHistory(s)) = &mut st.view { s.refresh_enabled(&st.clipboard_history, enabled); }
    true
}

/// Used by the release hook while still inside the input event.
pub fn drain_release_input(host: &dyn ClientHost, st: &mut State) {
    drain_screen_input(host, st);
    if let Some(action) = st.release_action.take() { apply_screen_action(host, st, action); }
}

fn local_utility_scope(host: &dyn ClientHost) -> Option<String> {
    host.local_player()?;
    host.client_session().client_server().and_then(|s| s.address.or(s.save_folder)).filter(|s| !s.trim().is_empty())
}

fn refresh_local_utilities(host: &dyn ClientHost, st: &mut State) {
    if let View::Utility(ScreenInstance::LocalUtilities(screen)) = &mut st.view {
        let snap = Snapshot::read(host);
        let current = local_utility_scope(host);
        screen.refresh_world(current.as_deref(), &snap);
    }
}

fn drain_screen_input(host: &dyn ClientHost, st: &mut State) -> bool {
    drain_utility_input(host, st);
    enum Intent {
        Clip(String),
        ClearHistory,
        EmojiClip(String),
        WikiUrl(String),
        WikiClipboard(screens::wiki::WikiClipboardIntent),
        EditorClip(String),
        TargetBlockClip(String),
        UuidClip(String),
        RecipeClip(String),
        EditorPaste,
        ThemePaste,
        Writes(Vec<(&'static str, String)>),
        Apply(String),
        Music(MusicOp),
        Sound(screens::sounds::SoundOp, f32, f32),
        SoundControl(screens::sounds::SoundControl),
    }
    let intent = match &mut st.view {
        View::Utility(ScreenInstance::About(s)) => s.pending_clipboard.take().map(Intent::Clip),
        View::Utility(ScreenInstance::Chest(s)) => {
            if s.pending_save_held {
                use crate::world::InventorySlot;
                let held = host.local_player().and_then(|_| host.local_held_stack(mod_api::Hand::Main));
                let slot = match held {
                    None => InventorySlot::Empty,
                    Some(stack) => host.item_to_snbt(&stack).map_or(InventorySlot::SerializationFailed, InventorySlot::Serialized),
                };
                s.save_held(&slot);
            }
            s.pending_clipboard.take().map(Intent::Clip)
        }
        View::Utility(ScreenInstance::ClipboardHistory(s)) => {
            if std::mem::take(&mut s.pending_clear) { Some(Intent::ClearHistory) }
            else { s.pending_clipboard.take().map(Intent::Clip) }
        },
        View::Utility(ScreenInstance::Emoji(s)) => s.pending_clipboard.take().map(Intent::EmojiClip),
        View::Utility(ScreenInstance::Wiki(s)) => s.pending_clipboard.take().map(Intent::WikiClipboard)
            .or_else(|| s.pending_url.take().map(Intent::WikiUrl)),
        View::Utility(ScreenInstance::TargetBlock(s)) => s.pending_clipboard.take().map(Intent::TargetBlockClip),
        View::Utility(ScreenInstance::Players(s)) => s.pending_clipboard.take().map(Intent::UuidClip),
        View::Utility(ScreenInstance::Recipes(s)) => s.pending_clipboard.take().map(Intent::RecipeClip),
        View::Utility(ScreenInstance::TextEditor(s)) => {
            if std::mem::take(&mut s.pending_paste) { Some(Intent::EditorPaste) }
            else { s.pending_clipboard.take().map(Intent::EditorClip) }
        },
        View::Utility(ScreenInstance::Themes(s)) => {
            if std::mem::take(&mut s.pending_paste) { Some(Intent::ThemePaste) } else { None }
        },
        View::Utility(ScreenInstance::Settings(s)) if host.local_player().is_some() => {
            let writes: Vec<_> = s.pending_writes.drain(..).map(|(k, v)| (k, v.to_string()))
                .chain(s.pending_percent_writes.drain(..).map(|(k, v)| (k, v.to_string()))).collect();
            if writes.is_empty() { None } else { Some(Intent::Writes(writes)) }
        }
        View::Utility(ScreenInstance::Selector(s)) => s.pending_apply.take().map(Intent::Apply),
        View::Utility(ScreenInstance::Music(s)) => s.pending.take().map(Intent::Music),
        View::Utility(ScreenInstance::CurrentSong(s)) => s.pending.take().map(Intent::Music),
        View::Utility(ScreenInstance::Sounds(s)) => s.pending_control.take().map(Intent::SoundControl)
            .or_else(|| s.pending.take().map(|op| Intent::Sound(op, s.volume, s.pitch))),
        _ => None,
    };
    match intent {
        Some(Intent::RecipeClip(text)) => {
            let success = copy_spotlight(host, st, &text);
            if let View::Utility(ScreenInstance::Recipes(s)) = &mut st.view { s.clipboard_result(success); }
        }
        Some(Intent::ClearHistory) => {
            let result = st.clipboard_history.clear(config_files(host));
            if let View::Utility(ScreenInstance::ClipboardHistory(s)) = &mut st.view {
                let enabled = settings::bool_value(host, settings::RETAIN_CLIPBOARD_HISTORY, false);
                s.refresh_enabled(&st.clipboard_history, enabled);
                if let Err(e) = result { s.error = Some(e); }
            }
        }
        Some(Intent::Clip(text)) => {
            copy_spotlight(host, st, &text);
        }
        Some(Intent::EmojiClip(text)) => {
            if let Err(error) = emoji_clipboard_result(&text, |value| copy_spotlight(host, st, value)) {
                st.toasts.push("Emoji", error, host.millis());
                return false;
            }
        }
        Some(Intent::WikiClipboard(screens::wiki::WikiClipboardIntent::Write(text))) => {
            let success = copy_spotlight(host, st, &text);
            if let View::Utility(ScreenInstance::Wiki(s)) = &mut st.view { s.clipboard_result(success); }
        }
        Some(Intent::WikiClipboard(screens::wiki::WikiClipboardIntent::Paste)) => {
            let text = host.clipboard_text();
            if let View::Utility(ScreenInstance::Wiki(s)) = &mut st.view { s.paste(text); }
        }
        Some(Intent::WikiUrl(url)) => {
            let success = host.open_url(&url);
            if let View::Utility(ScreenInstance::Wiki(s)) = &mut st.view { s.open_result(success); }
        }
        Some(Intent::UuidClip(text)) => {
            let valid = player_rows(host).iter().any(|r| crate::world::uuid_string(r.id) == text);
            let success = valid && copy_spotlight(host, st, &text);
            if let View::Utility(ScreenInstance::Players(s)) = &mut st.view { s.notice = Some(if !valid { "Player no longer online".into() } else if success { "Copied UUID to clipboard".into() } else { "Clipboard unavailable; not copied".into() }); }
        }
        Some(Intent::TargetBlockClip(text)) => {
            let success = copy_spotlight(host, st, &text);
            if let View::Utility(ScreenInstance::TargetBlock(s)) = &mut st.view { s.clipboard_result(success, &text); }
        }
        Some(Intent::EditorClip(text)) => {
            let success = copy_spotlight(host, st, &text);
            if let View::Utility(ScreenInstance::TextEditor(s)) = &mut st.view { s.clipboard_result(success); }
        }
        Some(Intent::EditorPaste) => {
            let text = host.clipboard_text();
            if let View::Utility(ScreenInstance::TextEditor(s)) = &mut st.view { s.paste(text); }
        }
        Some(Intent::ThemePaste) => {
            let text = host.clipboard_text();
            if let View::Utility(ScreenInstance::Themes(s)) = &mut st.view { s.paste(text); }
        }
        Some(Intent::Writes(writes)) => {
            if host.local_player().is_none() {
                st.toasts.push("Settings", "Settings unavailable outside a world", host.millis());
                return false;
            }
            apply_settings_writes(host, st, writes);
        }
        Some(Intent::Apply(text)) => {
            copy_spotlight(host, st, &text);
            st.toasts.push("Selector", &text, host.millis());
        }
        Some(Intent::Music(op)) => {
            apply_music_op(host, st, op);
            match &mut st.view {
                View::Utility(ScreenInstance::Music(m)) => m.sync(now_playing(&st.music), st.music.endless()),
                View::Utility(ScreenInstance::CurrentSong(s)) => s.sync(now_playing(&st.music)),
                _ => {}
            }
        }
        Some(Intent::Sound(op, volume, pitch)) => {
            use screens::sounds::SoundOp;
            st.sound_previews.retain(|(_, _, sound)| !matches!(sound.state(host), None | Some(mod_api::SoundState::Stopped)));
            let message = match op {
                SoundOp::Play(id) => {
                    let mut request = mod_api::SoundPlay::ui(&id);
                    request.volume = volume;
                    request.pitch = pitch;
                    match host.play_local_sound(&request, 0) {
                        Some(sound) => {
                            st.next_sound_id = st.next_sound_id.wrapping_add(1);
                            st.sound_previews.push((st.next_sound_id, id.clone(), sound));
                            format!("Queued preview: {id}")
                        }
                        None => format!("Could not play: {id}"),
                    }
                }
                SoundOp::StopAll => {
                    let failed = st.sound_previews.iter().filter(|(_, _, sound)| !sound.stop(host)).count();
                    st.sound_previews.retain(|(_, _, sound)| !matches!(sound.state(host), None | Some(mod_api::SoundState::Stopped)));
                    if failed == 0 { "Stopped previews".into() } else { format!("Could not stop {failed} previews") }
                }
            };
            if let View::Utility(ScreenInstance::Sounds(s)) = &mut st.view { s.result(message); }
        }
        Some(Intent::SoundControl(op)) => {
            use screens::sounds::SoundControl;
            let (id, result) = match op {
                SoundControl::Stop(id) => (id, st.sound_previews.iter().find(|(n, _, _)| *n == id).is_some_and(|(_, _, sound)| sound.stop(host))),
                SoundControl::Volume(id, value) => (id, st.sound_previews.iter().find(|(n, _, _)| *n == id).is_some_and(|(_, _, sound)| sound.fade(host, value, 0))),
                SoundControl::Pitch(id, value) => (id, st.sound_previews.iter().find(|(n, _, _)| *n == id).is_some_and(|(_, _, sound)| sound.set_pitch(host, value))),
            };
            if let View::Utility(ScreenInstance::Sounds(s)) = &mut st.view {
                s.result(if result { "Preview updated".into() } else { format!("Preview {id} unavailable") });
            }
        }
        None => {}
    }
    true
}

fn drain_utility_input(host: &dyn ClientHost, st: &mut State) {
    enum Intent { Copy(String), InventoryCopy(String), Clear(u64), Paste, Folder, Url(String), Report(String) }
    let mut intents = Vec::new();
    match &mut st.view {
        View::Utility(ScreenInstance::InventorySearch(s)) => {
            if let Some(text) = s.pending_clipboard.take() { intents.push(Intent::InventoryCopy(text)); }
            if let Some(epoch) = s.pending_clear.take() { intents.push(Intent::Clear(epoch)); }
        }
        View::Utility(ScreenInstance::LocalUtilities(s)) => {
            s.drain_host_input(host);
            if let Some(text) = s.pending_clipboard.take() { intents.push(Intent::Copy(text)); }
            if std::mem::take(&mut s.pending_paste) { intents.push(Intent::Paste); }
            if std::mem::take(&mut s.pending_open_screenshots) { intents.push(Intent::Folder); }
        }
        View::Utility(ScreenInstance::Mods(s)) => {
            if let Some(url) = s.pending_open_url.take() { intents.push(Intent::Url(url)); }
        }
        View::Utility(ScreenInstance::Diagnostics(s)) => {
            if let Some(text) = s.pending_clipboard.take() { intents.push(Intent::Copy(text)); }
            if let Some(report) = s.pending_report.take() { intents.push(Intent::Report(report)); }
        }
        _ => {}
    }
    for intent in intents {
        match intent {
            Intent::Copy(text) => {
                if !copy_spotlight(host, st, &text) { st.toasts.push("Clipboard", "Clipboard unavailable; not copied", host.millis()); }
            }
            Intent::InventoryCopy(text) => {
                let success = copy_spotlight(host, st, &text);
                if let View::Utility(ScreenInstance::InventorySearch(s)) = &mut st.view { s.clipboard_result(success); }
            }
            Intent::Clear(epoch) => {
                let result = if host.local_player().is_none() {
                    Err(crate::inventory_index::IndexError::Invalid("Join a world first".into()))
                } else {
                    let mut index = st.inventory_index.borrow_mut();
                    index.tick(host, crate::utilities::now_millis()).and_then(|_| {
                        if index.epoch() != epoch { Err(crate::inventory_index::IndexError::Invalid("World changed; clear cancelled".into())) }
                        else { index.clear_remembered(config_files(host)) }
                    })
                };
                if let View::Utility(ScreenInstance::InventorySearch(s)) = &mut st.view { s.clear_result(result); }
            }
            Intent::Paste => {
                let text = host.clipboard_text();
                if let View::Utility(ScreenInstance::LocalUtilities(s)) = &mut st.view { s.paste(text); }
            }
            Intent::Folder => {
                if !host.open_folder(mod_api::ClientFolder::Screenshots) { st.toasts.push("Screenshots", "Could not open screenshots folder", host.millis()); }
            }
            Intent::Url(url) => {
                let success = commands::mods::web_url(&url).is_some() && host.open_url(&url);
                if let View::Utility(ScreenInstance::Mods(s)) = &mut st.view {
                    s.set_status(if success { "Opened confirmed link" } else { "Could not open link" }.into());
                }
            }
            Intent::Report(report) => {
                st.report_serial = st.report_serial.wrapping_add(1);
                let result = write_report(config_files(host), &report, crate::utilities::now_millis(), st.report_serial);
                if let View::Utility(ScreenInstance::Diagnostics(s)) = &mut st.view { s.report_result(result); }
            }
        }
    }
}

fn write_report(files: &dyn mod_api::ConfigFiles, report: &str, time: i64, serial: u64) -> Result<(), String> {
    let path = mod_api::ConfigPath::new(&format!("spotlight/reports/report-{time}-{serial}.txt")).map_err(|e| e.to_string())?;
    if files.stat(&path).map_err(|e| e.to_string())?.is_some() { return Err("Report destination already exists; not overwritten".into()); }
    match files.read(&path) {
        Err(mod_api::ConfigFileError::NotFound) => {},
        Ok(_) => return Err("Report destination already exists; not overwritten".into()),
        Err(error) => return Err(error.to_string()),
    }
    files.write(&path, report.as_bytes()).map_err(|e| e.to_string())
}

fn apply_music_op(host: &dyn ClientHost, st: &mut State, op: MusicOp) {
    match op {
        MusicOp::Play(id) => {
            if !st.music.select(&id) || !st.music.play(host) {
                st.toasts.push("Music", "Track unavailable; request not applied", host.millis());
            }
        }
        MusicOp::TogglePause => {
            if !st.music.toggle_pause(host) {
                st.toasts.push("Music", "Pause request rejected; playback state unchanged", host.millis());
            }
        }
        MusicOp::Stop => {
            if !st.music.stop(host) {
                st.toasts.push("Music", "Stop request rejected; playback state unchanged", host.millis());
            }
        }
        MusicOp::Endless(v) => {
            let previous = st.music.endless();
            st.music.set_endless(v);
            if let Err(error) = st.music.save_prefs(config_files(host)) {
                st.music.set_endless(previous);
                st.toasts.push("Music", &format!("Preferences not saved: {error}"), host.millis());
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Input routing (called from lib.rs screen_*_pre hooks, own_screen guarded)
// ---------------------------------------------------------------------------

pub fn on_key(host: &dyn ClientHost, st: &mut State, event: &ScreenKeyPressedPreEvent<'_>) {
    if event.repeat && matches!(st.view, View::Utility(ScreenInstance::Quit(_) | ScreenInstance::Settings(_)))
        && !matches!(event.key, "key.keyboard.left" | "key.keyboard.right" | "key.keyboard.up" | "key.keyboard.down") { return; }
    let opened_by_mapping = st.close_key.is_none() && host.local_player().is_some()
        && host.key_mapping_matches(MOD_ID, "palette", event.key, event.modifiers);
    if st.close_key_pristine && st.palette.query.is_empty() && st.palette.is_root() && !event.repeat
        && (st.close_key.as_deref() == Some(event.key) || opened_by_mapping) && st.opening_key.is_none()
        && settings::close_on_open_key(host) && matches!(st.view, View::Palette) {
        request_close(st);
        st.suppress_open_char = true;
        return;
    }
    if !st.palette.query.is_empty() || matches!(event.key, "key.keyboard.backspace" | "key.keyboard.delete") { st.close_key_pristine = false; }

    refresh_local_utilities(host, st);
    let snap = Snapshot::read(host);
    update_chat_scope(host, st, snap.in_world);
    refresh_storage_screen(host, st, &snap);
    let key = event.key;
    let modifiers = event.modifiers;
    if st.drag_button.take().is_some() {
        match &mut st.view {
            View::Utility(ScreenInstance::TextEditor(s)) => s.release(),
            View::Utility(ScreenInstance::Settings(s)) => s.cancel_drag(),
            View::Utility(ScreenInstance::Vault(s)) => s.cancel_drag(),
            View::Utility(ScreenInstance::Chest(s)) => s.cancel_drag(),
            View::Utility(ScreenInstance::Themes(s)) => { s.release(); }
            View::Utility(ScreenInstance::Locations(s)) => s.release(),
            View::Utility(ScreenInstance::Macros(s)) => s.release(),
            _ => {}
        }
        if key == "key.keyboard.escape" { return; }
    }
    match &mut st.view {
        View::Palette => {
            st.palette.update_access(&snap);
            let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
            if modifiers == primary {
                match key {
                    "key.keyboard.v" => { if let Some(text) = host.clipboard_text() { st.palette.paste(&text); } return; }
                    "key.keyboard.c" | "key.keyboard.x" => {
                        let text = st.palette.selected_text();
                        if !text.is_empty() && copy_spotlight(host, st, &text) && key == "key.keyboard.x" { st.palette.cut_selection(); }
                        return;
                    }
                    _ => {}
                }
            }

            let action = st.palette.key(key, modifiers);
            queue_palette_action(host, st, action);
        }
        View::Game(g) => {
            if key == "key.keyboard.escape" {
                st.view = View::Palette;
                st.palette.reset();
            } else {
                g.key(key);
            }
        }
        View::Utility(s) => {
            feed_clipboard(host, s);
            let primary = if cfg!(target_os = "macos") { 8 } else { 2 };
            if modifiers == primary && matches!(key, "key.keyboard.c" | "key.keyboard.x") {
                let text = match s {
                    ScreenInstance::Locations(loc) => loc.selected_text(),
                    ScreenInstance::Macros(mac) => mac.selected_text(),
                    ScreenInstance::Music(music) => music.selected_text(),
                    ScreenInstance::Sounds(sound) => sound.selected_text(),
                    _ => None,
                };
                if let Some(text) = text {
                    if !text.is_empty() && copy_spotlight(host, st, &text) && key == "key.keyboard.x" {
                        match &mut st.view {
                            View::Utility(ScreenInstance::Locations(loc)) => loc.cut_selection(),
                            View::Utility(ScreenInstance::Macros(mac)) => mac.cut_selection(),
                            View::Utility(ScreenInstance::Music(music)) => music.cut_selection(),
                            View::Utility(ScreenInstance::Sounds(sound)) => sound.cut_selection(),
                            _ => {}
                        }
                    }
                    return;
                }
            }
            if modifiers == primary && key == "key.keyboard.v" {
                match s {
                    ScreenInstance::InventorySearch(screen) => { if let Some(text) = host.clipboard_text() { screen.paste(&text); } return; }
                    ScreenInstance::Music(music) => { if let Some(text) = host.clipboard_text() { music.paste(&text); } return; }
                    ScreenInstance::Sounds(sound) if sound.selected_text().is_some() => { if let Some(text) = host.clipboard_text() { sound.paste(&text); } return; }
                    _ => {}
                }
                if let ScreenInstance::Macros(mac) = s {
                    if let Some(text) = host.clipboard_text() {
                        if mac.paste_edit(&text) { return; }
                    }
                }
            }
            // Locations paste: Ctrl+V reads the clipboard (input-event-only).
            if let ScreenInstance::Locations(loc) = s {
                if key == "key.keyboard.v" && modifiers == if cfg!(target_os = "macos") { 8 } else { 2 } {
                    if let Some(text) = host.clipboard_text() {
                        let action = loc.paste(&text);
                        drain_screen_input(host, st);
                        apply_screen_action(host, st, action);
                        return;
                    }
                }
            }
            let action = match s {
                ScreenInstance::Chat(chat) => chat.key(key, &mut st.history),
                _ => s.key(key, modifiers, &mut st.history),
            };
            if drain_screen_input(host, st) { apply_screen_action(host, st, action); }
        }
    }
}

pub fn on_key_release_with_modifiers(st: &mut State, key: &str, modifiers: u32) {
    if let View::Utility(ScreenInstance::HotkeyCapture(screen)) = &mut st.view { screen.key_released(key, modifiers); }
    on_key_release(st, key);
}

pub fn on_key_release(st: &mut State, key: &str) {
    if st.opening_key.as_deref() == Some(key) {
        st.opening_key = None;
        st.suppress_open_char = false;
    }
    if let View::Game(GameInstance::Dino(game)) = &mut st.view { game.key_release(key); }
}

pub fn on_ch(host: &dyn ClientHost, st: &mut State, event: &ScreenCharTypedPreEvent<'_>) {
    if std::mem::take(&mut st.suppress_open_char) { return; }
    st.close_key_pristine = false;
    refresh_local_utilities(host, st);
    match &mut st.view {
        View::Palette => st.palette.ch(event.c),
        View::Game(_) => {}
        View::Utility(s) => {
            feed_clipboard(host, s);
            match s {
                ScreenInstance::Chat(chat) => chat.ch(event.c, &st.history),
                _ => s.ch(event.c, &st.history),
            }
            drain_screen_input(host, st);
        }
    }
}

pub fn on_click(host: &dyn ClientHost, st: &mut State, event: &ScreenMouseButtonPressedPreEvent<'_>) {
    st.close_key_pristine = false;
    refresh_local_utilities(host, st);
    let snap = Snapshot::read(host);
    update_chat_scope(host, st, snap.in_world);
    refresh_storage_screen(host, st, &snap);
    if event.button != 0 && event.button != 1 { return; }
    if event.button == 1 && !matches!(st.view, View::Palette | View::Utility(ScreenInstance::Vault(_) | ScreenInstance::Chest(_))) { return; }
    let size = input_size(st, event.screen.rect);
    let mouse = if matches!(st.view, View::Palette) { event.screen.mouse.map(|v| v / st.palette_scale) } else { event.screen.mouse };
    match &mut st.view {
        View::Palette => {
            st.palette.update_access(&snap);
            if event.button == 1 {
                st.palette.context_menu(mouse, size);
                return;
            }
            if !st.palette.overlay_open() && st.music.now_playing().is_some() && st.palette.music_hit(mouse, size) {
                open_screen(st, ScreenKind::CurrentSong, host);
                return;
            }
            let action = st.palette.click(mouse, size);
            queue_palette_action(host, st, action);
        }
        View::Game(game) => {
            match crate::games::hit_test(size, mouse, matches!(game, GameInstance::Tetris(_))) {
                Some(crate::games::Button::Restart) => { game.key("key.keyboard.r"); }
                Some(crate::games::Button::Pause) => { game.key("key.keyboard.p"); }
                Some(crate::games::Button::Back) => { st.view = View::Palette; st.palette.reset(); }
                None => {}
            }
        }
        View::Utility(s) => {
            feed_clipboard(host, s);
            let captured = match s {
                ScreenInstance::Settings(settings) => settings.begin_drag(mouse, size),
                ScreenInstance::Vault(vault) => vault.begin_drag(mouse, size, event.button == 1, event.modifiers & 1 != 0),
                ScreenInstance::Chest(chest) => chest.begin_drag(mouse, size, event.button == 1, event.modifiers & 1 != 0),
                _ => false,
            };
            if captured { st.drag_button = Some(event.button); return; }
            st.drag_button = None;
            let action = match s {
                ScreenInstance::Chat(chat) => chat.click(mouse, size, &mut st.history),
                ScreenInstance::Vault(vault) => vault.click_with_button(mouse, size, event.button == 1, event.modifiers & 1 != 0),
                ScreenInstance::Chest(chest) => chest.click_with_button(mouse, size, event.button == 1, event.modifiers & 1 != 0),
                ScreenInstance::TextEditor(editor) => {
                    let action = editor.click(mouse, size);
                    st.drag_button = Some(0);
                    action
                }
                ScreenInstance::Themes(themes) => {
                    let action = themes.click(mouse, size);
                    if event.button == 0 { st.drag_button = Some(0); }
                    action
                }
                ScreenInstance::Locations(loc) => {
                    let action = loc.click(mouse, size);
                    if event.button == 0 { st.drag_button = Some(0); }
                    action
                }
                ScreenInstance::Macros(mac) => {
                    let action = mac.click(mouse, size);
                    if event.button == 0 { st.drag_button = Some(0); }
                    action
                }
                _ => s.click(mouse, size, &mut st.history),
            };
            if drain_screen_input(host, st) { apply_screen_action(host, st, action); }
        }
    }
}

pub fn on_drag(st: &mut State, event: &ScreenMouseDraggedPreEvent<'_>) {
    if st.drag_button != Some(event.button) { return; }
    let size = input_size(st, event.screen.rect);
    match &mut st.view {
        View::Utility(ScreenInstance::Settings(s)) => s.drag(event.screen.mouse, size),
        View::Utility(ScreenInstance::TextEditor(s)) => s.drag(event.screen.mouse, size),
        View::Utility(ScreenInstance::Vault(s)) => s.drag(event.screen.mouse, size),
        View::Utility(ScreenInstance::Chest(s)) => s.drag(event.screen.mouse, size),
        View::Utility(ScreenInstance::Themes(s)) => { s.drag(event.screen.mouse, size); }
        View::Utility(ScreenInstance::Locations(s)) => s.drag(event.screen.mouse, size),
        View::Utility(ScreenInstance::Macros(s)) => s.drag(event.screen.mouse, size),
        _ => {}
    }
}

pub fn on_release(st: &mut State, event: &ScreenMouseButtonReleasedPreEvent<'_>) {
    if st.drag_button != Some(event.button) { return; }
    st.drag_button = None;
    let size = input_size(st, event.screen.rect);
    match &mut st.view {
        View::Utility(ScreenInstance::Settings(s)) => st.release_action = Some(s.release()),
        View::Utility(ScreenInstance::TextEditor(s)) => s.release(),
        View::Utility(ScreenInstance::Vault(s)) => { s.end_drag(event.screen.mouse, size, event.button == 1); }
        View::Utility(ScreenInstance::Chest(s)) => { s.end_drag(event.screen.mouse, size, event.button == 1); }
        View::Utility(ScreenInstance::Themes(s)) => { s.release(); }
        View::Utility(ScreenInstance::Locations(s)) => s.release(),
        View::Utility(ScreenInstance::Macros(s)) => s.release(),
        _ => {}
    }
}

pub fn on_scroll(host: &dyn ClientHost, st: &mut State, event: &ScreenMouseScrolledPreEvent<'_>) {
    let size = input_size(st, event.screen.rect);
    match &mut st.view {
        View::Palette => st.palette.scroll(event.scroll[1]),
        View::Game(_) => {}
        View::Utility(s) => {
            if let ScreenInstance::Heads(heads) = s {
                heads.scroll_at(event.scroll[1], event.screen.mouse, size);
            } else if let ScreenInstance::TextEditor(editor) = s {
                editor.scroll_at(event.scroll[1], event.screen.mouse, size);
            } else {
                s.scroll(event.scroll[1]);
            }
            drain_screen_input(host, st);
        }
    }
}

/// Macros reads the clipboard through the coordinator inside an input hook.
fn feed_clipboard(host: &dyn ClientHost, s: &mut ScreenInstance) {
    if let ScreenInstance::Macros(m) = s {
        if let Some(text) = host.clipboard_text() {
            m.set_clipboard(text);
        }
    }
}

// ---------------------------------------------------------------------------
// Draw routing
// ---------------------------------------------------------------------------

// DrawContext has translation but no GUI scale; map palette primitives and input together.
struct PaletteDraw<'a> { draw: &'a mut dyn DrawContext, scale: f32 }
impl DrawContext for PaletteDraw<'_> {
    fn size(&self) -> [f32; 2] { self.draw.size().map(|v| v / self.scale) }
    fn fill(&mut self, rect: [f32; 4], color: u32) { self.draw.fill(rect.map(|v| v * self.scale), color); }
    fn text(&mut self, text: &str, at: [f32; 2], color: u32, shadow: bool) {
        if self.scale == 1.0 { self.draw.text(text, at, color, shadow); }
        else { self.draw.text_scaled(text, at.map(|v| v * self.scale), color, shadow, self.scale); }
    }
    fn text_width(&self, text: &str) -> f32 { self.draw.text_width(text) }
    fn item_stack(&mut self, stack: &mod_api::ItemStack, at: [f32; 2], size: f32) -> bool {
        self.draw.item_stack(stack, at.map(|v| v * self.scale), size * self.scale)
    }
    fn push_clip(&mut self, rect: [f32; 4]) -> Result<(), mod_api::GuiClipRefusal> { self.draw.push_clip(rect.map(|v| v * self.scale)) }
    fn pop_clip(&mut self) -> Result<(), mod_api::GuiClipRefusal> { self.draw.pop_clip() }
}

pub fn draw_view(host: &dyn ClientHost, st: &mut State, event: &mut ScreenRenderPostEvent<'_>) {
    if st.safe_mode {
        st.theme = crate::themes::Theme::default();
        st.palette.theme = st.theme.clone();
    }
    if let View::Utility(ScreenInstance::ClipboardHistory(screen)) = &mut st.view {
        screen.refresh_enabled(&st.clipboard_history, settings::bool_value(host, settings::RETAIN_CLIPBOARD_HISTORY, false));
    }
    let size = event.draw.size();
    st.draw_size = Some(size);
    let mouse = event.screen.mouse;
    let now = host.millis();
    match &mut st.view {
        View::Palette => {
            st.palette.update_access(&Snapshot::read(host));
            st.palette.poll_search();
            let speed = settings::percent_value(host, settings::ANIMATION_SPEED) as f32 / 100.0;
            let animation = if st.animations { ((now.saturating_sub(st.intro_started) as f32) * speed / 180.0).clamp(0.0, 1.0) } else { 1.0 };
            let dy = (1.0 - animation) * 12.0;
            event.draw.fill([0.0, 0.0, size[0], size[1]], st.palette.theme.argb(crate::themes::ThemeColor::Overlay));
            if event.draw.push_clip([0.0, 0.0, size[0], size[1]]).is_ok() {
                event.draw.translate([0.0, dy]);
                let mc = if host.local_player().is_some() { mc_clock(host.clock().map_or(0, |clock| clock.day_time)) } else { "—".into() };
                let track = st.music.now_playing().map(|t| format!("{} {}", if st.music.paused() { "Paused" } else { "♫" }, t.label()));
                let scale = st.palette_scale;
                let mut draw = PaletteDraw { draw: event.draw, scale };
                st.palette.draw(&mut draw, size.map(|v| v / scale), [mouse[0] / scale, (mouse[1] - dy) / scale], now,
                    [&mc, &irl_clock()], track.as_deref(), &st.recommendations);
                if st.palette.is_root() && settings::side_preview(host) && size[0] / scale >= st.palette.theme.metric(crate::themes::ThemeMetric::PaletteWidth) as f32 + 472.0 {
                    if let Some(def) = st.palette.results.get(st.palette.selected).and_then(|&i| commands::catalog().get(i)) {
                        let x = (size[0] / scale + st.palette.theme.metric(crate::themes::ThemeMetric::PaletteWidth) as f32) / 2.0 + 8.0;
                        draw.fill([x, 70.0, 220.0, 82.0], st.palette.theme.argb(crate::themes::ThemeColor::PanelBackground));
                        draw.text(def.name, [x + 8.0, 78.0], screens::TEXT, false);
                        let text = screens::fit(&draw, def.description, 204.0);
                        draw.text(&text, [x + 8.0, 96.0], screens::MUTED, false);
                        let hint = if cfg!(target_os = "macos") { "Cmd+K · Actions" } else { "Ctrl+K · Actions" };
                        draw.text(hint, [x + 8.0, 126.0], screens::MUTED, false);
                    }
                }
                let _ = event.draw.translate([0.0, -dy]);
                let _ = event.draw.pop_clip();
            }
        },
        View::Game(g) => screens::with_theme(&st.theme, || g.draw(event.draw, size)),
        View::Utility(ScreenInstance::Heads(s)) => screens::with_theme(&st.theme, || s.draw_with_previews(event.draw, size, mouse, now, |snbt| host.item_from_snbt(snbt))),
        View::Utility(ScreenInstance::Recipes(s)) => screens::with_theme(&st.theme, || {
            let creative = host.local_player().and_then(|p| p.is_creative(host)).unwrap_or(false);
            s.draw_with_tooltips(event.draw, size, mouse, now, &mut |draw, stack, at| {
                let Some(elements) = mod_api::ItemResource::of(stack).tooltip(host, false, creative) else { return false };
                let lines: Vec<_> = elements.into_iter().filter_map(|element| match element {
                    mod_api::TooltipElement::Text(mut text, rgba) => {
                        if rgba != u32::MAX { text.style.color = Some(format!("#{:06X}", rgba & 0xFFFFFF)); }
                        Some(text)
                    }
                    mod_api::TooltipElement::Image(_) => None,
                }).collect();
                !lines.is_empty() && draw.gui_tooltip(&lines, at).is_ok()
            });
        }),
        View::Utility(s) => screens::with_theme(&st.theme, || s.draw(event.draw, size, mouse, now)),
    }
}

// ---------------------------------------------------------------------------
// Tick: boot, drains, game/screen ticks, snapshot refresh
// ---------------------------------------------------------------------------

pub fn tick(host: &mut dyn ClientHost, st: &mut State) {
    if !host.window_focused() || !owns_input(host, st) {
        st.drag_button = None;
        match &mut st.view {
            View::Utility(ScreenInstance::TextEditor(s)) => s.release(),
            View::Utility(ScreenInstance::Settings(s)) => s.cancel_drag(),
            View::Utility(ScreenInstance::Vault(s)) => s.cancel_drag(),
            View::Utility(ScreenInstance::Chest(s)) => s.cancel_drag(),
            View::Utility(ScreenInstance::Themes(s)) => { s.release(); }
            View::Utility(ScreenInstance::Locations(s)) => s.release(),
            View::Utility(ScreenInstance::Macros(s)) => s.release(),
            View::Game(GameInstance::Dino(s)) => s.key_release("key.keyboard.down"),
            _ => {}
        }
    }
    let snap = Snapshot::read(host);
    if st.refresh_music && owns_input(host, st) { refresh_music_catalog(host, st); }
    if st.command_settings.bindings().any(|(_, binding)| !binding.chord.is_empty()) {
        let pressed = settings::hotkeys::poll_pressed(host, cfg!(target_os = "macos"));
        evaluate_hotkeys(host, st, &pressed, true, false);
    }
    if !snap.in_world {
        if st.chat_scope.is_some() || st.inventory_active { disconnect(st); }
        let _ = st.death_recorder.observe(None, None, None, None, crate::utilities::now_millis());
        tick_menu(host, st, &snap);
        return;
    }
    st.animations = settings::animations(host);
    st.palette_scale = settings::percent_value(host, settings::PALETTE_SIZE) as f32 / 100.0;
    st.theme = session_theme(host, st.safe_mode);
    boot(host, st, &snap);
    update_chat_scope(host, st, snap.in_world);
    st.retain_chat_history = settings::retain_chat_history(host);
    if !st.retain_chat_history { st.history.clear_retained(); }
    st.inventory_active = true;
    let files = *st.vault_files.get_or_insert_with(|| vault_files(host));
    // Don't invalidate an open editor's revision with a background archive commit.
    if !matches!(st.view, View::Utility(ScreenInstance::Chest(_) | ScreenInstance::Kits(_) | ScreenInstance::Vault(_))) {
        let menu = screens::vault::archive_menu(host).unwrap_or_default();
        if let Err(error) = st.archive_capture.observe_menu(files, &snap.inventory_slots, &menu) {
            st.toasts.push("Item archive", &format!("{error} · Reopen archive to retry"), host.millis());
        }
    }
    let _ = st.inventory_index.borrow_mut().tick(host, crate::utilities::now_millis());
    tick_local_deaths(host, st, &snap);
    if st.refresh_metadata { refresh_item_metadata(host, st); }

    if owns_input(host, st) && matches!(st.view, View::Palette) {
        st.palette.poll_search();
        st.palette.refresh_item_context(host);
    } else {
        st.palette.cancel_search();
    }
    if snap.in_world && matches!(st.view, View::Palette) {
        st.palette.grid_mode = settings::grid_mode(host);
        st.palette.theme = session_theme(host, st.safe_mode);
    }
    if matches!(st.view, View::Palette) && !st.palette.overlay_open() { update_recommendations(host, st, &snap); }
    drain_keygen(host, st);

    // Palette action queue (existing pattern).
    if let Some(action) = st.pending.take() {
        apply_palette_action(host, st, action, &snap);
    }
    if owns_input(host, st) {
        for action in std::mem::take(&mut st.hotkey_actions) { apply_palette_action(host, st, action, &snap); }
    }
    let find = match &mut st.view {
        View::Utility(ScreenInstance::Find(s)) => s.pending.take().map(|id| (s.command, id)),
        _ => None,
    };
    if let Some((command, id)) = find { start_search(host, st, &snap, command, &id); }
    tick_search(host, st, &snap);
    st.bundle_tick = st.bundle_tick.saturating_add(1);
    let operation = match &mut st.view {
        View::Utility(ScreenInstance::CustomCommands(s)) => s.pending.take(),
        _ => None,
    };
    if let Some(op) = operation {
        let result = match op {
            screens::custom_commands::Operation::Enable(source, enabled) => custom_commands::set_enabled(config_files(host), &source, enabled),
            screens::custom_commands::Operation::Remove(source) => custom_commands::remove(config_files(host), &source),
        };
        if let Err(error) = result { st.toasts.push("Custom commands", &error, host.millis()); }
        st.bundle_fingerprint = None;
        st.bundle_tick = 20;
    }
    if st.bundle_tick >= 20 {
        st.bundle_tick = 0;
        reload_bundles(host, st);
    }
    if std::mem::take(&mut st.pending_chat_send) { send_screen_chat(host, st); }
    // Screen `&mut` intents.
    for cmd in st.pending_sends.drain(..) {
        let _ = host.send_chat(&cmd);
    }
    if let Some(prefill) = st.pending_open_chat.take() {
        st.screen_requests.push(ScreenRequest::OpenChat(prefill));
    }

    // Heads worker results + profile keys.
    st.heads.tick(config_files(host));
    for reply in st.fetcher.drain() {
        if let Some(key) = reply.key {
            st.keyring.insert(reply.uuid, key);
        }
    }

    // Game tick.
    if let View::Game(g) = &mut st.view {
        g.tick();
        if g.over() && !st.game_over_toasted {
            st.game_over_toasted = true;
            st.toasts.push("Game", &g.status(), host.millis());
        }
    }

    st.sound_previews.retain(|(_, _, sound)| !matches!(sound.state(host), None | Some(mod_api::SoundState::Stopped)));
    if let View::Utility(ScreenInstance::Sounds(s)) = &mut st.view {
        s.sync_playing(st.sound_previews.iter().map(|(id, name, _)| screens::sounds::PlayingSound { id: *id, name: name.clone() }).collect());
    }
    if let View::Utility(ScreenInstance::Players(s)) = &mut st.view { s.refresh(player_rows(host), host.client_session().client_latency()); }
    // Screen tick + snapshot-driven refresh + pending drains.
    if let View::Utility(s) = &mut st.view {
        if let ScreenInstance::Notifications(screen) = s {
            screen.refresh(st.toasts.history().cloned().collect());
        }
        s.tick();
    }
    if matches!(st.view, View::Utility(ScreenInstance::Chat(_))) && st.chat_scope.is_some() {
        let players = online(host);
        let name = local_name(host);
        let session = SessionInfo { id: st.session_id, server: server_label(host) };
        if let Some(keys) = &st.chat_keys {
            let ctx = route_ctx(host, keys, &session, &players, &name);
            for (id, player) in &players {
                if st.history.conversation(*id).is_none() { let _ = st.history.open(player, &ctx); }
            }
        }
    }
    refresh_screen(host, st, &snap);
    if let View::Utility(ScreenInstance::Enchants(screen)) = &mut st.view { screen.update(host, &snap); }
    drain_utility_tick(host, st);
    drain_screen_tick(host, st);
    drain_item_copies(host, st, &snap);
}

fn tick_menu(host: &mut dyn ClientHost, st: &mut State, snap: &Snapshot) {
    if !owns_input(host, st) { st.palette.cancel_search(); return; }
    for action in std::mem::take(&mut st.hotkey_actions) { apply_palette_action(host, st, action, snap); }
    if matches!(st.view, View::Palette) { st.palette.poll_search(); }
    else { st.palette.cancel_search(); }
    if let Some(action) = st.pending.take() { apply_palette_action(host, st, action, snap); }
    if !st.pending_sends.is_empty() || !st.pending_item_copies.is_empty() || st.pending_open_chat.is_some() || st.pending_chat_send {
        st.toasts.push("Spotlight", "Join a world first", host.millis());
        st.pending_sends.clear();
        st.pending_item_copies.clear();
        st.pending_open_chat = None;
        st.pending_chat_send = false;
    }
    if let View::Game(game) = &mut st.view {
        game.tick();
        if game.over() && !st.game_over_toasted {
            st.game_over_toasted = true;
            st.toasts.push("Game", &game.status(), host.millis());
        }
    }
    if let View::Utility(screen) = &mut st.view {
        if let ScreenInstance::Notifications(notifications) = screen {
            notifications.refresh(st.toasts.history().cloned().collect());
        }
        screen.tick();
    }
    refresh_local_utilities(host, st);
    drain_utility_tick(host, st);
    // These views have no world-backed refresh or mutation queues.
    match &mut st.view {
        View::Utility(ScreenInstance::Tasks(tasks)) => {
            if tasks.pending_stop.take().is_some() { st.search = None; }
            tasks.refresh(tasks_snapshot(&st.heads, st.search.as_ref()));
        }
        View::Utility(ScreenInstance::Music(screen)) => screen.sync(now_playing(&st.music), st.music.endless()),
        View::Utility(ScreenInstance::CurrentSong(screen)) => screen.sync(now_playing(&st.music)),
        _ => {}
    }
}

fn reload_bundles(host: &dyn ClientHost, st: &mut State) {
    if st.safe_mode { return; }
    let files = config_files(host);
    let result = custom_commands::fingerprint(files).and_then(|fingerprint| {
        if st.bundle_fingerprint.as_ref() == Some(&fingerprint) { return Ok(None); }
        let bundles = custom_commands::reload(files)?;
        let fingerprint = custom_commands::fingerprint(files)?;
        Ok(Some((bundles, fingerprint)))
    });
    match result {
        Ok(None) => return,
        Ok(Some((bundles, fingerprint))) => {
            st.bundle_fingerprint = Some(fingerprint);
            st.bundle_error = None;
            let custom: Vec<_> = bundles.iter().filter(|b| b.enabled && b.error.is_none()).flat_map(|b| b.commands.iter().cloned()).collect();
            if st.palette.custom != custom {
                st.palette.custom = custom;
                st.palette.refresh();
            }
            if let View::Utility(ScreenInstance::CustomCommands(s)) = &mut st.view { s.refresh(bundles.clone()); }
            st.bundles = bundles;
        }
        Err(error) => {
            st.bundle_fingerprint = None;
            if st.bundle_error.as_deref() != Some(&error) { st.toasts.push("Custom commands", &error, host.millis()); }
            st.bundle_error = Some(error);
            st.bundles.clear();
            st.palette.custom.clear();
            st.palette.refresh();
            if let View::Utility(ScreenInstance::CustomCommands(s)) = &mut st.view { s.refresh(Vec::new()); }
        }
    }
}

fn boot(host: &mut dyn ClientHost, st: &mut State, snap: &Snapshot) {
    if st.booted || !snap.in_world {
        return;
    }
    st.booted = true;
    st.retain_chat_history = settings::retain_chat_history(host);
    // Never retain under the fallback "local" label: it is not a connection identity.
    if let Some(server) = host.client_session().client_server().and_then(|s| s.address.or(s.save_folder)).filter(|s| !s.trim().is_empty()) {
        st.history.join(local_uuid(host), &server, st.retain_chat_history);
    }
    reload_command_settings(host, st);
    let files = config_files(host);
    st.heads.load_caches(files);
    let _ = st.music.load_prefs(files);
    // Own keypair: load on the hook thread; generate off-thread when missing.
    match ChatKeys::load(files) {
        Ok(Some(k)) => st.chat_keys = Some(k),
        Ok(None) => spawn_keygen(st, false),
        Err(_) => spawn_keygen(st, true),
    }
}

fn spawn_keygen(st: &mut State, ephemeral: bool) {
    st.keygen_ephemeral = ephemeral;
    let (tx, rx) = std::sync::mpsc::channel();
    st.keygen_rx = Some(rx);
    std::thread::Builder::new()
        .name("spotlight-keygen".into())
        .spawn(move || {
            if let Ok(keys) = ChatKeys::generate() {
                let _ = tx.send(keys);
            }
        })
        .ok();
}

fn drain_keygen(host: &mut dyn ClientHost, st: &mut State) {
    let Some(rx) = &st.keygen_rx else { return };
    match rx.try_recv() {
        Ok(keys) => {
            if !st.keygen_ephemeral {
                let _ = keys.save(config_files(host));
            }
            st.chat_keys = Some(keys);
            st.keygen_rx = None;
        }
        Err(std::sync::mpsc::TryRecvError::Empty) => {}
        Err(std::sync::mpsc::TryRecvError::Disconnected) => st.keygen_rx = None,
    }
}

fn tick_local_deaths(host: &dyn ClientHost, st: &mut State, snap: &Snapshot) {
    let Some(current_scope) = local_utility_scope(host) else {
        let _ = st.death_recorder.observe(None, None, None, None, crate::utilities::now_millis());
        return;
    };
    let location = snap.position.zip(snap.dimension.as_ref()).map(|(p, dimension)| crate::storage::SavedLocation {
        id: "death".into(), name: "Death".into(), x: p[0], y: p[1], z: p[2],
        dimension: dimension.clone(), scope: current_scope.clone(),
    });
    let alive = snap.health.and_then(|(health, _, _)| health.is_finite().then_some(health > 0.0));
    let observed = st.death_recorder.observe(Some((st.session_id, current_scope)), alive, location, None, crate::utilities::now_millis());
    if let Err(error) = &observed { st.toasts.push("Death history", &error.to_string(), host.millis()); }
    st.death_retry = st.death_retry.saturating_add(1);
    if matches!(observed, Ok(true)) || st.death_retry >= 100 {
        st.death_retry = 0;
        if st.death_recorder.pending_count() == 0 { return; }
        for error in st.death_recorder.flush(config_files(host)) { st.toasts.push("Death history", &error, host.millis()); }
        if let View::Utility(ScreenInstance::LocalUtilities(screen)) = &mut st.view {
            screen.set_pending_deaths(st.death_recorder.pending_count());
        }
    }
}

fn diagnostic_data(host: &dyn ClientHost, tool: commands::diagnostics::Tool, query: &str, metrics: &commands::diagnostics::Metrics) -> commands::diagnostics::DiagnosticData {
    use commands::diagnostics::{DiagnosticData, Tool};
    // The client_session accessor itself is WorldOnly, even for frame statistics.
    if host.local_player().is_none() {
        return match tool {
            Tool::Performance => DiagnosticData::new(commands::diagnostics::performance_lines(None)),
            Tool::Report => DiagnosticData::report(host.game_version(), host.horizon_version(), None, metrics),
            Tool::Diagnostics => commands::diagnostics::read_data(tool, host, query, metrics),
            _ => DiagnosticData::new(vec!["Join a world first".into()]),
        };
    }
    commands::diagnostics::read_data(tool, host, query, metrics)
}

fn diagnostic_metrics(st: &State) -> commands::diagnostics::Metrics {
    commands::diagnostics::Metrics { safe_mode: st.safe_mode, inventory_cache_entries: Some(st.inventory_index.borrow().sources().len()), ..Default::default() }
}

fn drain_utility_tick(host: &mut dyn ClientHost, st: &mut State) {
    let refresh = matches!(&st.view, View::Utility(ScreenInstance::Diagnostics(s)) if s.pending_refresh);
    let metrics = refresh.then(|| diagnostic_metrics(st));
    match &mut st.view {
        View::Utility(ScreenInstance::Diagnostics(s)) => {
            if let Some(metrics) = metrics {
                s.set_data(diagnostic_data(host, s.tool(), s.query(), &metrics));
            }
        }
        View::Utility(ScreenInstance::Settings(s)) => {
            if let Some((key, modifiers)) = s.pending_binding.take() {
                if host.set_keybind(MOD_ID, "palette", &key, modifiers) {
                    s.set_binding_label(&key, modifiers);
                    s.set_keybinds(host.all_keybinds());
                } else {
                    st.toasts.push("Spotlight", "Opening key unchanged: binding rejected", host.millis());
                }
            }
        }
        View::Utility(ScreenInstance::Quit(s)) => { s.drain_host_quit(host); }
        View::Utility(ScreenInstance::LocalUtilities(s)) => {
            if std::mem::take(&mut s.pending_screenshot) {
                let message = match host.request_screenshot() {
                    Ok(()) => "Screenshot requested; native save notification confirms completion".into(),
                    Err(error) => format!("Screenshot request failed: {error:?}"),
                };
                st.toasts.push("Screenshots", &message, host.millis());
            }
        }
        View::Utility(ScreenInstance::InventorySearch(s)) => {
            if let Some(request) = s.pending_open.take() {
                let result = st.inventory_index.borrow().resolve_open(host, &request);
                match result {
                    Ok(crate::inventory_index::LiveSource::Container(_)) if st.overlay => {
                        st.screen_requests.push(ScreenRequest::DismissOverlay);
                    }
                    Ok(_) => st.screen_requests.push(ScreenRequest::OpenInventory { index: st.inventory_index.clone(), request }),
                    Err(error) => s.open_result(Err(error)),
                }
            }
        }
        _ => {}
    }
}

fn refresh_storage_screen(host: &dyn ClientHost, st: &mut State, snap: &Snapshot) {
    let location_scope = (snap.in_world && matches!(st.view, View::Utility(ScreenInstance::Locations(_)))).then(|| scope(host));
    match &mut st.view {
        View::Utility(ScreenInstance::Look(screen)) => screen.refresh(snap),
        View::Utility(ScreenInstance::Locations(screen)) => screen.refresh(location_scope.as_deref().unwrap_or(""), snap),
        View::Utility(ScreenInstance::Fill(screen)) if snap.in_world => screen.sync_host(host),
        View::Utility(ScreenInstance::ClipboardHistory(screen)) => {
            let enabled = settings::bool_value(host, settings::RETAIN_CLIPBOARD_HISTORY, false);
            st.clipboard_history.load(config_files(host), enabled);
            screen.refresh_enabled(&st.clipboard_history, enabled);
        }
        View::Utility(ScreenInstance::Banner(b)) => b.refresh_world(host, snap),
        View::Utility(ScreenInstance::Chest(c)) => c.refresh_world(snap),
        View::Utility(ScreenInstance::Kits(k)) => k.refresh_world(snap),
        View::Utility(ScreenInstance::Vault(v)) => v.refresh_world(host, snap),
        _ => {}
    }
}

fn refresh_screen(host: &dyn ClientHost, st: &mut State, snap: &Snapshot) {
    refresh_storage_screen(host, st, snap);
    // Disjoint field borrows: the screen lives in st.view; music/heads are read
    // from their own fields.
    match &mut st.view {
        View::Utility(ScreenInstance::InventorySearch(s)) => s.set_origin(snap.dimension.as_deref(), snap.position),
        View::Utility(ScreenInstance::LocalUtilities(s)) => {
            let current = local_utility_scope(host);
            s.refresh_world(current.as_deref(), snap);
        }
        View::Utility(ScreenInstance::Chat(s)) => s.refresh(&st.history),
        View::Utility(ScreenInstance::Tasks(t)) => t.refresh(tasks_snapshot(&st.heads, st.search.as_ref())),
        View::Utility(ScreenInstance::Heads(h)) => {
            h.sync(st.heads.heads(st.heads_cat.as_deref()), st.heads.status().to_string());
        }
        View::Utility(ScreenInstance::Music(m)) => m.sync(now_playing(&st.music), st.music.endless()),
        View::Utility(ScreenInstance::CurrentSong(s)) => s.sync(now_playing(&st.music)),
        View::Utility(ScreenInstance::Macros(m)) => {
            m.refresh_world(snap, Some(local_name(host)).filter(|n| !n.is_empty()));
            m.set_online_players(host.client_session().client_tab_list().map(|t| t.entries.into_iter().map(|e| e.name).collect()));
        }

        View::Utility(ScreenInstance::Recipes(r)) => {
            if std::mem::take(&mut r.pending_reload) { r.reload(host); }
            r.update_inventory(host);
        },
        View::Utility(ScreenInstance::Selector(s)) if snap.in_world && st.bundle_tick == 0 => s.update_catalogs(selector_catalogs(host)),
        _ => {}
    }
}

fn drain_item_copies(host: &mut dyn ClientHost, st: &mut State, snap: &Snapshot) {
    if st.pending_item_copies.is_empty() { return; }
    let commands = std::mem::take(&mut st.pending_item_copies);
    if let Err(reason) = screens::vault::creative_gate(snap.in_world, snap.gamemode) {
        st.toasts.push("Item copies", &reason, host.millis());
        return;
    }
    if !permissions::permission_granted(2, snap.permission_level) {
        st.toasts.push("Item copies", "Cannot verify permission level 2; nothing sent", host.millis());
        return;
    }
    for (sent, cmd) in commands.iter().enumerate() {
        if let Err(error) = host.send_chat(cmd) {
            st.toasts.push("Item copies", &format!("Sent {sent}/{} requests: {error}", commands.len()), host.millis());
            break;
        }
    }
}

fn drain_screen_tick(host: &mut dyn ClientHost, st: &mut State) {
    match &mut st.view {
        View::Utility(ScreenInstance::Skull(sk)) => {
            if let Some(cmd) = sk.pending_give.take() {
                let _ = host.send_chat(&cmd);
            }
        }
        View::Utility(ScreenInstance::Heads(h)) => {
            if std::mem::take(&mut h.pending_server_refresh) { h.sync_server(crate::heads::server_heads(host)); }
            if let Some((cat, force)) = h.pending_refresh.take() {
                st.heads_cat = cat.clone();
                let _ = st.heads.refresh(cat.as_deref(), force);
            }
            for snbt in std::mem::take(&mut h.pending_stacks) {
                let result = match host.item_from_snbt(&snbt) {
                    None => Err("Invalid head stack".to_string()),
                    Some(stack) => match host.give_stack(&stack) {
                        Ok(None) => Ok(()),
                        Ok(Some(_)) => Err("Inventory full".to_string()),
                        Err(error) => Err(format!("{error:?}")),
                    },
                };
                h.give_result(result);
            }
        }
        View::Utility(ScreenInstance::Kits(k)) => st.pending_item_copies.append(&mut k.pending_sends),
        View::Utility(ScreenInstance::Look(l)) => {
            if let Some([yaw, pitch]) = l.pending_look.take() {
                let _ = host.set_local_rotation(yaw, pitch);
            }
        }
        View::Utility(ScreenInstance::Locations(l)) => {
            if let Some([yaw, pitch]) = l.pending_look.take() {
                let _ = host.set_local_rotation(yaw, pitch);
            }
        }
        View::Utility(ScreenInstance::Tasks(t)) => {
            if let Some(stop) = t.pending_stop.take() {
                if matches!(stop, Stop::All | Stop::One(2)) { st.search = None; }
                t.refresh(tasks_snapshot(&st.heads, st.search.as_ref()));
            }
        }
        _ => {}
    }
}

// ---------------------------------------------------------------------------
// Palette action application (existing lib.rs behavior, gates preserved)
// ---------------------------------------------------------------------------

fn session_theme(host: &dyn ClientHost, safe_mode: bool) -> crate::themes::Theme {
    if safe_mode || host.local_player().is_none() { crate::themes::Theme::default() }
    else { screens::themes_ui::ThemesUiScreen::current(config_files(host)).1 }
}

fn toggle_safe_mode(host: &dyn ClientHost, st: &mut State) {
    st.safe_mode = !st.safe_mode;
    st.theme = session_theme(host, st.safe_mode);
    st.palette.theme = st.theme.clone();
    st.pending_sends.clear();
    st.pending_item_copies.clear();
    st.pending_open_chat = None;
    st.hotkey_actions.clear();
    st.pending = None;
    st.recipe_parent = None;
    st.hotkey_parent = None;
    st.view = View::Palette;
    st.palette.reset();
    st.bundle_fingerprint = None;
    st.bundle_tick = 20;
    st.toasts.push("Safe mode", if st.safe_mode {
        "Enabled for this session; saved configurations unchanged"
    } else { "Disabled; saved customizations restored" }, host.millis());
}

fn record_palette(host: &dyn ClientHost, st: &mut State, index: Option<usize>, item: Option<&str>) {
    if host.local_player().is_none() { return; }
    if let Err(error) = st.palette.record_success(config_files(host), index, item) {
        st.toasts.push("Spotlight", &format!("History not saved: {error}"), host.millis());
    }
}

fn apply_settings_writes(host: &dyn ClientHost, st: &mut State, writes: Vec<(&'static str, String)>) {
    for (key, value) in writes {
        host.set_setting(MOD_ID, key, &value);
        if key == settings::RETAIN_CLIPBOARD_HISTORY && value == "false" {
            st.clipboard_history = crate::clipboard::ClipboardHistory::default();
        }
        if key == settings::RETAIN_CHAT_HISTORY {
            st.retain_chat_history = value == "true";
            if !st.retain_chat_history { st.history.clear_retained(); }
        }
    }
    st.animations = settings::animations(host);
    st.palette.grid_mode = settings::grid_mode(host);
    st.palette_scale = settings::percent_value(host, settings::PALETTE_SIZE) as f32 / 100.0;
    if !settings::close_on_open_key(host) { st.close_key = None; }
}

fn adjust_palette_setting(host: &dyn ClientHost, st: &mut State, files: &'static dyn mod_api::ConfigFiles, id: &str, direction: i8) {
    if !matches!(direction, -1 | 1) || !crate::palette_model::adjustable_setting(id) { return; }
    if host.local_player().is_none() {
        st.toasts.push("Settings", "Settings unavailable outside a world", host.millis());
        return;
    }
    let mut screen = settings_screen(host, files);
    screen.focus_setting(id);
    let action = if crate::palette_model::slider_setting(id) {
        let key = if direction < 0 { "key.keyboard.left" } else { "key.keyboard.right" };
        // ponytail: five persisted 1% steps through the public screen API; batch if a setter is exposed.
        let registrar_key = if id == "setting:palette_size" { settings::PALETTE_SIZE } else { settings::ANIMATION_SPEED };
        let current = settings::percent_value(host, registrar_key);
        let target = (current as i32 + i32::from(direction) * 5).clamp(50, 200) as u16;
        let mut action = ScreenAction::None;
        for _ in 0..current.abs_diff(target) {
            action = screen.key(key, 0);
            if matches!(action, ScreenAction::Toast(_)) { break; }
        }
        action
    } else { screen.key("key.keyboard.enter", 0) };
    let writes = screen.pending_writes.drain(..).map(|(k, v)| (k, v.to_string()))
        .chain(screen.pending_percent_writes.drain(..).map(|(k, v)| (k, v.to_string()))).collect();
    // A cleanup error may accompany a successful property write. Always drain it.
    apply_settings_writes(host, st, writes);
    apply_screen_action(host, st, action);
}

fn queue_palette_action(host: &dyn ClientHost, st: &mut State, action: palette::Action) {
    if let Some(request) = st.palette.take_request() {
        match request {
            palette::Request::BindHotkey { id, title } => open_hotkey_capture(host, st, id, title),
            palette::Request::AdjustSetting { id, direction } => {
                adjust_palette_setting(host, st, config_files(host), id, direction);
            }
            palette::Request::FocusSetting(id) => {
                open_screen(st, ScreenKind::Settings, host);
                if let View::Utility(ScreenInstance::Settings(screen)) = &mut st.view {
                    screen.focus_setting(id);
                    if id == "setting:hotkey" { screen.key("key.keyboard.enter", 0); }
                }
            }
            palette::Request::Native(request) => {
                let result = match request.id.as_str() {
                    "brew" => crate::utilities::brewing_path(host, &request.text),
                    "map" if host.local_player().is_none() => Err("Join a world for block colors".into()),
                    "map" => crate::utilities::map_colors(host, &request.text).map_err(|e| e.to_string()),
                    _ => Err("Unknown calculator".into()),
                };
                st.palette.native_result(&request, result);
            }
        }
        return;
    }
    let screen = match action {
        palette::Action::OpenLocations => Some(ScreenKind::Locations),
        palette::Action::OpenMacros => Some(ScreenKind::Macros),
        palette::Action::OpenSelector => Some(ScreenKind::Selector),
        _ => None,
    };
    if let Some(screen) = screen {
        open_screen(st, screen, host);
        return;
    }
    if let palette::Action::CopyCalculation(text) = &action {
        let success = copy_spotlight(host, st, text);
        st.palette.calculation_copy_result(text, success);
        return;
    }
    if action == palette::Action::Favorite {
        if let Err(error) = st.palette.toggle_favorite(config_files(host)) {
            st.toasts.push("Spotlight", &format!("Favorite not saved: {error}"), host.millis());
        }
        return;
    }
    if let palette::Action::ItemCommand { index, item, .. } = &action {
        if commands::catalog().get(*index).is_some_and(|def| def.name == "copy_item_id") {
            let snap = Snapshot::read(host);
            let text = if let Some(reason) = commands::unavailable_reason(&commands::catalog()[*index], &snap) { reason }
                else if copy_spotlight(host, st, item) { record_palette(host, st, Some(*index), Some(item)); format!("Copied: {item}") }
                else { "Clipboard copy failed".to_string() };
            st.toasts.push("copy_item_id", &text, host.millis());
            st.pending = Some(palette::Action::Close);
            return;
        }
    }
    if let palette::Action::Execute(idx) = &action {
        if let Some(def) = commands::catalog().get(*idx) {
            if matches!(def.name, "copy_coordinates" | "copy_item_id") {
                let snap = Snapshot::read(host);
                let text = match commands::execute_checked(def, "", &snap) {
                    commands::Outcome::Copy(text) => {
                        if copy_spotlight(host, st, &text) { record_palette(host, st, Some(*idx), None); format!("Copied: {text}") }
                        else { "Clipboard copy failed".to_string() }
                    }
                    commands::Outcome::Toast(text) => text,
                    _ => "Command unavailable".to_string(),
                };
                st.toasts.push(def.name, &text, host.millis());
                st.pending = Some(palette::Action::Close);
                return;
            }
        }
    }
    if !matches!(action, palette::Action::None) {
        st.pending = Some(action);
    }
}

fn apply_palette_action(host: &mut dyn ClientHost, st: &mut State, action: palette::Action, snap: &Snapshot) {
    let now = host.millis();
    match action {
        palette::Action::None | palette::Action::Favorite | palette::Action::CopyCalculation(_)
        | palette::Action::OpenLocations | palette::Action::OpenMacros | palette::Action::OpenSelector => {}
        palette::Action::Close => request_close(st),
        palette::Action::Execute(idx) => {
            if idx >= commands::catalog().len() {
                if let Some(command) = st.palette.custom.get(idx - commands::catalog().len()).cloned() {
                    if run_custom(host, st, &command, "", snap) { record_palette(host, st, Some(idx), None); }
                }
                return;
            }
            let Some(def) = commands::catalog().get(idx) else { return };
            if def.name == "safe_mode" {
                toggle_safe_mode(host, st);
                return;
            }
            if def.name == "find_inventory" && commands::unavailable_reason(def, snap).is_none() {
                open_screen(st, ScreenKind::InventorySearch, host);
                record_palette(host, st, Some(idx), None);
                return;
            }
            if matches!(def.name, "tp" | "add_location" | "spawn_location") {
                if let Some(reason) = commands::unavailable_reason(def, snap) {
                    st.toasts.push(def.name, &reason, now);
                    return;
                }
                let mut locations = screens::LocationsScreen::new(config_files(host), scope(host), snap);
                if def.name == "spawn_location" {
                    match locations.teleport_id("spawn") {
                        ScreenAction::Send(cmd) => match host.send_chat(&cmd) {
                            Ok(()) => { record_palette(host, st, Some(idx), None); request_close(st); }
                            Err(e) => st.toasts.push(def.name, &format!("{e}"), now),
                        },
                        ScreenAction::Toast(text) => st.toasts.push(def.name, &text, now),
                        _ => {}
                    }
                } else {
                    if def.name == "add_location" {
                        if let ScreenAction::Toast(text) = locations.start_add() {
                            st.toasts.push(def.name, &text, now);
                            return;
                        }
                    }
                    record_palette(host, st, Some(idx), None);
                    st.view = View::Utility(ScreenInstance::Locations(locations));
                }
                return;
            }
            if def.name == "targeted_block" {
                if let Some(reason) = commands::unavailable_reason(def, snap) {
                    st.toasts.push(def.name, &reason, now);
                    return;
                }
                if open_target_block(host, st) { record_palette(host, st, Some(idx), None); }
                return;
            }
            if matches!(def.name, "find_blocks" | "find_entities") {
                if let Some(reason) = commands::unavailable_reason(def, snap) {
                    st.toasts.push(def.name, &reason, now);
                } else {
                    record_palette(host, st, Some(idx), None);
                    let target = if def.name == "find_blocks" && settings::recommendations(host) {
                                            snap.target_block.as_ref().map(|(_, state)| state.split('[').next().unwrap_or(state).to_owned())
                                        } else { None };
                                        st.view = View::Utility(ScreenInstance::Find(screens::find::FindScreen::with_recommendation(def.name, target)));
                }
                return;
            }
            // Screen/game openers: gate first, then switch view (keep screen open).
            if let Some(target) = command_open(def.name) {
                if let Some(reason) = commands::unavailable_reason(def, snap) {
                    st.toasts.push(def.name, &reason.replace('\n', " · "), now);
                    request_close(st);
                } else {
                    record_palette(host, st, Some(idx), None);
                    open(st, target, host);
                }
                return;
            }
            if let Some(reason) = commands::unavailable_reason(def, snap) {
                st.toasts.push(def.name, &reason, now);
                return;
            }
            match commands::execute_checked(def, "", snap) {
                commands::Outcome::Toast(text) => {
                    record_palette(host, st, Some(idx), None);
                    st.toasts.push(def.name, &text.replace('\n', " · "), now);
                    request_close(st);
                }
                commands::Outcome::Send(cmd) => {
                    if host.send_chat(&cmd).is_ok() { record_palette(host, st, Some(idx), None); }
                    st.toasts.push(def.name, &cmd, now);
                    request_close(st);
                }
                commands::Outcome::OpenChat(prefill) => {
                    st.screen_requests.push(ScreenRequest::OpenChat(prefill));
                }
                commands::Outcome::Copy(_) => {
                    st.toasts.push(def.name, "Clipboard copy requires an input event", now);
                    request_close(st);
                }
                commands::Outcome::None => {
                    st.toasts.push(def.name, "Command unavailable", now);
                    request_close(st);
                }
            }
        }
        palette::Action::ItemCommand { index, item, quantity } => {
            let Some(def) = commands::catalog().get(index) else { return };
            if let Some(reason) = commands::unavailable_reason(def, snap) {
                st.toasts.push(def.name, &reason, now);
                return;
            }
            match def.name {
                "find_inventory" | "inventory_search" => {
                    st.view = View::Utility(ScreenInstance::InventorySearch(screens::inventory_search::InventorySearchScreen::new(st.inventory_index.clone(), &item)));
                    record_palette(host, st, Some(index), Some(&item));
                }
                "command_give" => {
                    let cmd = format!("/give @s {item} {quantity}");
                    match host.send_chat(&cmd) {
                        Ok(()) => { record_palette(host, st, Some(index), Some(&item)); request_close(st); }
                        Err(e) => st.toasts.push(def.name, &format!("{e}"), now),
                    }
                }
                "creative_give" => {
                    let result = mod_api::Identifier::parse(&item).ok()
                        .and_then(|id| host.item_key(&id))
                        .ok_or_else(|| "Unknown item".to_string())
                        .and_then(|key| {
                            let limit = host.max_stack_size(key).ok_or_else(|| "Item stack limit unavailable".to_string())?;
                            creative_give_quantity(quantity, limit)?;
                            host.give(key, quantity)
                        });
                    match result {
                        Ok(()) => {
                            record_palette(host, st, Some(index), Some(&item));
                            st.toasts.push(def.name, "Creative give requested; server may reject", now);
                            request_close(st);
                        }
                        Err(e) => st.toasts.push(def.name, &e, now),
                    }
                },
                _ => {
                    if let commands::Outcome::Toast(text) = commands::execute_checked(def, &item, snap) {
                        record_palette(host, st, Some(index), Some(&item));
                        st.toasts.push(def.name, &text, now);
                        request_close(st);
                    }
                }
            }
        }
        palette::Action::Send(cmd) => {
            if !snap.in_world {
                st.toasts.push("Command", "Join a world first", now);
                return;
            }
            let input = cmd.strip_prefix('/').unwrap_or(&cmd);
            let end = input.find(char::is_whitespace).unwrap_or(input.len());
            match custom_commands::resolve(&st.bundles, &input[..end]) {
                Ok(Some(command)) => {
                    let command = command.clone();
                    if run_custom(host, st, &command, input[end..].trim(), snap) { record_palette(host, st, None, None); }
                    return;
                }
                Err(error) => { st.toasts.push("Custom commands", &error, now); return; }
                Ok(None) => {}
            }
            if host.send_chat(&cmd).is_ok() { record_palette(host, st, None, None); }
            st.toasts.push("Command", &cmd, now);
            request_close(st);
        }
    }
}

fn run_custom(host: &mut dyn ClientHost, st: &mut State, command: &custom_commands::CustomCommand, args: &str, snap: &Snapshot) -> bool {
    if st.safe_mode {
        st.toasts.push("Safe mode", "Custom commands and macros are disabled", host.millis());
        return false;
    }
    let access = permissions::Access { menu_safe: command.menu_safe, min_permission: command.permission, gamemode: None };
    let ctx = permissions::Ctx { in_menu: !snap.in_world, permission_granted: permissions::permission_granted(command.permission, snap.permission_level), gamemode: snap.gamemode };
    if let Some(reason) = permissions::access_reason(access, &ctx).or_else(|| {
        (!permissions::permission_granted(command.permission, snap.permission_level)).then(|| format!("Requires permission level {}", command.permission))
    }) {
        st.toasts.push(&command.name, &reason, host.millis());
        return false;
    }
    if args.is_empty() && custom_commands::needs_args(&command.template) {
        st.palette.query = format!("/{} ", command.name);
        st.palette.refresh();
        return false;
    }
    let name = local_name(host);
    let expanded = custom_commands::expand_template(&command.template, args, Some(name.as_str()).filter(|n| !n.is_empty()), snap.position.map(|p| (p[0], p[1], p[2])), snap.dimension.as_deref());
    let actions = match custom_commands::checked_actions(&expanded) {
        Ok(actions) => actions,
        Err(error) => { st.toasts.push(&command.name, &error, host.millis()); return false; }
    };
    for action in actions {
        let text = match action { custom_commands::Action::Slash(s) | custom_commands::Action::Chat(s) => s };
        if let Err(error) = host.send_chat(&text) {
            st.toasts.push(&command.name, &format!("Send failed: {error:?}"), host.millis());
            return false;
        }
    }
    request_close(st);
    true
}

// ---------------------------------------------------------------------------
// Music hook
// ---------------------------------------------------------------------------

pub fn music_hook(st: &State, event: &mut MusicEvent<'_>) {
    st.music.apply_music(event);
}

// ---------------------------------------------------------------------------
// Chat hooks
// ---------------------------------------------------------------------------

fn update_chat_scope(host: &dyn ClientHost, st: &mut State, in_world: bool) {
    let id = local_uuid(host);
    let current = if in_world && id != 0 {
        host.client_session().client_server().and_then(|s| s.address.or(s.save_folder))
            .filter(|s| !s.trim().is_empty()).map(|s| (id, s.to_ascii_lowercase()))
    } else { None };
    if current != st.chat_scope {
        if st.chat_scope.is_some() { disconnect(st); }
        st.chat_scope = current;
        st.retain_chat_history = settings::retain_chat_history(host);
        if let Some((account, server)) = &st.chat_scope { st.history.join(*account, server, st.retain_chat_history); }
    }
}

fn send_screen_chat(host: &mut dyn ClientHost, st: &mut State) {
    let current = host.client_session().client_server().and_then(|s| s.address.or(s.save_folder))
        .filter(|s| !s.trim().is_empty()).map(|s| (local_uuid(host), s.to_ascii_lowercase()));
    if current.is_none() || current != st.chat_scope || local_uuid(host) == 0 {
        if let View::Utility(ScreenInstance::Chat(s)) = &mut st.view { s.error = Some("Connection changed; message not sent".into()); s.refresh(&st.history); }
        return;
    }
    let players = online(host);
    let selected = match &st.view { View::Utility(ScreenInstance::Chat(s)) => s.selected(), _ => return };
    let recipient = selected.and_then(|id| players.iter().find(|(uuid, _)| *uuid == id))
        .map(|(uuid, name)| chat::Recipient { uuid: *uuid, name: name.clone(), key: st.keyring.get(*uuid).cloned() });
    if let Some(id) = selected { if st.keyring.get(id).is_none() { st.fetcher.request(id); } }
    let Some(keys) = st.chat_keys.as_ref() else {
        if let View::Utility(ScreenInstance::Chat(s)) = &mut st.view { s.error = Some("Chat keys unavailable".into()); s.refresh(&st.history); }
        return;
    };
    let View::Utility(ScreenInstance::Chat(s)) = &mut st.view else { return };
    s.send(&st.history, true, local_uuid(host), recipient.as_ref(), keys.public());
    let Some(intent) = s.pending_send.take() else { return };
    let payload = if intent.command { format!("/{}", intent.payload) } else { intent.payload.clone() };
    match host.send_chat(&payload) {
        Ok(()) => {
            if let Some(id) = intent.conversation {
                let name = local_name(host);
                let session = SessionInfo { id: st.session_id, server: server_label(host) };
                let ctx = route_ctx(host, keys, &session, &players, &name);
                st.history.add_outgoing(id, &intent.text, intent.mode.is_some(), &ctx);
            }
            s.sent(&intent, &st.history);
        }
        Err(error) => { s.error = Some(error); s.refresh(&st.history); }
    }
}

fn route_ctx<'a>(
    host: &dyn ClientHost,
    keys: &'a ChatKeys,
    session: &'a SessionInfo,
    online: &'a [(u128, String)],
    name: &'a str,
) -> RouteCtx<'a> {
    RouteCtx {
        local_uuid: local_uuid(host),
        local_name: name,
        private_key: keys.private(),
        online,
        session,
        now_ms: crate::utilities::now_millis() as u64,
    }
}

pub fn chat_received(host: &mut dyn ClientHost, st: &mut State, event: &mut mod_api::ClientChatReceivedEvent<'_>) -> Flow {
    update_chat_scope(host, st, Snapshot::read(host).in_world);
    if st.chat_scope.is_none() { return Flow::Continue; }
    let plain = match host.text_string(event.message) {
        Ok(s) => s,
        Err(_) => return Flow::Cancel,
    };
    if chat::strip_chat_formatting(&plain).starts_with(crate::crypto::SPOTLIGHT_HEADER) {
        *event.message = Text::literal(chat::REJECTED_SPOTLIGHT);
        return Flow::Continue;
    }
    if st.chat_keys.is_none() {
        return Flow::Continue;
    }
    let online = online(host);
    let name = local_name(host);
    let server = server_label(host);
    let sender = event.sender;
    let sender_name = online
        .iter()
        .find(|(id, _)| *id == sender)
        .map(|(_, n)| n.clone())
        .unwrap_or_default();

    // Ask for a key we don't have yet (off-thread; drains on the tick).
    if sender != 0 && st.keyring.get(sender).is_none() {
        st.fetcher.request(sender);
    }

    let ev = if event.system {
        ChatEvent::System { text: &plain, overlay: event.overlay }
    } else if event.chat_type == Some("minecraft:msg_command_incoming") {
        ChatEvent::DmIncoming { sender, sender_name: &sender_name, text: &plain }
    } else if sender != 0 {
        ChatEvent::PlayerChat { sender, sender_name: &sender_name, text: &plain }
    } else {
        ChatEvent::System { text: &plain, overlay: event.overlay }
    };

    let session = SessionInfo { id: st.session_id, server };
    let Some(ctx) = st.chat_keys.as_ref().map(|keys| {
        route_ctx(host, keys, &session, &online, &name)
    }) else {
        return Flow::Continue;
    };
    let routed = st.history.route(ev, &ctx);

    // Replace raw ciphertext with the decrypted line in the vanilla HUD.
    if crate::crypto::starts_with_packet(&chat::strip_chat_formatting(&plain)) {
        let last = match routed {
            Routed::Direct(id) => st.history.messages(Some(id)).last(),
            Routed::Public => st.history.messages(None).last(),
            Routed::Skipped => None,
        };
        if let Some(msg) = last {
            *event.message = Text::literal(msg.text.clone());
        }
    }
    Flow::Continue
}

pub fn chat_send(host: &mut dyn ClientHost, st: &mut State, event: &mut mod_api::ClientChatEvent<'_>) -> Flow {
    let msg = event.original_message;
    // Only /msg-style DMs can be encrypted; everything else passes through.
    let Some((target, text)) = parse_dm(msg) else {
        return Flow::Continue;
    };
    update_chat_scope(host, st, Snapshot::read(host).in_world);
    if st.chat_scope.is_none() {
        st.toasts.push("Chat", "Connection unavailable; DM blocked", host.millis());
        return Flow::Cancel;
    }
    let online = online(host);
    let Some((uuid, name)) = online.iter().find(|(_, n)| n.eq_ignore_ascii_case(target)) else {
        if st.history.requires_plaintext_confirmation(0) {
            st.toasts.push("Chat", "Plaintext DM blocked after disconnect", host.millis());
            return Flow::Cancel;
        }
        return Flow::Continue;
    };
    let Some(mode) = st.history.encryption_mode(*uuid) else {
        // Only explicit confirmation in the chat screen permits plaintext.
        if st.history.requires_plaintext_confirmation(*uuid) {
            st.toasts.push("Chat", "Plaintext DM blocked after disconnect", host.millis());
            return Flow::Cancel;
        }
        // Plain outgoing DM: log it for history parity.
        if let Some(keys) = st.chat_keys.as_ref() {
            let lname = local_name(host);
            let server = server_label(host);
            let session = SessionInfo { id: st.session_id, server };
            let ctx = route_ctx(host, keys, &session, &online, &lname);
            st.history.add_outgoing(*uuid, text, false, &ctx);
        }
        return Flow::Continue;
    };
    let Some(keys) = st.chat_keys.as_ref() else {
        st.toasts.push("Chat", "Chat keys unavailable", host.millis());
        return Flow::Cancel;
    };
    let recipient = chat::Recipient {
        uuid: *uuid,
        name: name.clone(),
        key: st.keyring.get(*uuid).cloned(),
    };
    match chat::prepare_send(local_uuid(host), &recipient, text, mode, keys.public()) {
        Ok(command) => {
            *event.message = command;
            let lname = local_name(host);
            let server = server_label(host);
            let session = SessionInfo { id: st.session_id, server };
            let ctx = route_ctx(host, keys, &session, &online, &lname);
            st.history.add_outgoing(*uuid, text, true, &ctx);
            Flow::Continue
        }
        Err(e) => {
            // fail closed: never send plaintext when encryption was requested
            st.toasts.push("Chat", &e.to_string(), host.millis());
            Flow::Cancel
        }
    }
}

#[cfg(test)]
mod integration_tests {
    use super::*;
    use crate::storage::tests::MockFiles;

    struct TitleHost;
    impl mod_api::Host for TitleHost {}
    mod_api::impl_host_areas!(TitleHost);
    impl mod_api::ClientHost for TitleHost {}
    impl mod_api::prelude::MenusClientHost for TitleHost {
        fn local_player(&self) -> Option<mod_api::PlayerRef> { None }
    }
    impl mod_api::prelude::ClientInputClientHost for TitleHost {
        fn all_keybinds(&self) -> Vec<mod_api::RegisteredKeyBind> { Vec::new() }
        fn mod_key(&self, _: &str, _: &str) -> Option<(String, mod_api::ClientModifiers)> { None }
        fn set_keybind(&mut self, owner: &str, id: &str, key: &str, modifiers: u32) -> bool {
            assert_eq!((owner, id, key, modifiers), (MOD_ID, "palette", "key.keyboard.k", 2));
            true
        }
        fn millis(&self) -> u64 { 100 }
        fn modifiers(&self) -> mod_api::ClientModifiers { mod_api::ClientModifiers::new(0) }
    }
    impl mod_api::prelude::ScreensClientHost for TitleHost {
        fn current_screen(&self) -> Option<mod_api::ScreenIdentity> { None }
        fn mod_screen(&self) -> Option<&str> { None }
        fn is_key_down(&self, _: &str) -> bool { false }
        fn window_focused(&self) -> bool { true }
        fn mod_screen_open(&mut self, _: &str) -> bool { true }
    }
    mod_api::impl_client_host_areas!(TitleHost, except(menus, client_input, screens));

    #[test]
    fn safe_mode_blocks_all_custom_paths_without_world_or_file_reads() {
        let mut state = State::default();
        state.overlay = true;
        state.pending_sends.push("/say queued macro".into());
        let index = commands::catalog().iter().position(|def| def.name == "safe_mode").unwrap();
        apply_palette_action(&mut TitleHost, &mut state, palette::Action::Execute(index), &Snapshot::default());
        assert!(state.safe_mode);
        assert!(state.overlay);
        assert!(state.pending_sends.is_empty());
        for kind in [ScreenKind::Macros, ScreenKind::CustomCommands, ScreenKind::Themes] {
            open_screen(&mut state, kind, &TitleHost);
            assert!(matches!(state.view, View::Palette));
        }
        let command = custom_commands::CustomCommand {
            name: "test".into(), aliases: vec![], description: String::new(), template: "/say blocked".into(),
            permission: 0, menu_safe: true, source: "test.json".into(),
        };
        assert!(!run_custom(&mut TitleHost, &mut state, &command, "", &Snapshot::default()));
        assert!(diagnostic_metrics(&state).safe_mode);
        disconnect(&mut state);
        assert!(state.safe_mode, "safe mode lasts the client session, not one connection");
        apply_palette_action(&mut TitleHost, &mut state, palette::Action::Execute(index), &Snapshot::default());
        assert!(!state.safe_mode);
        assert!(state.bundle_fingerprint.is_none());
    }

    #[test]
    fn legacy_vault_is_not_shadowed_by_an_empty_bulk_store() {
        use mod_api::ConfigFiles;
        let files = MockFiles::new();
        assert!(!use_legacy_vault(&files));
        crate::storage::Vault::default().save(&files).unwrap();
        assert!(use_legacy_vault(&files));
        files.delete(&mod_api::ConfigPath::new(crate::storage::VAULT_FILE).unwrap()).unwrap();
        assert!(use_legacy_vault(&files), "revision-only recovery must remain reachable");
        let corrupt = MockFiles::new();
        corrupt.put(crate::storage::VAULT_FILE, b"corrupt".to_vec());
        assert!(use_legacy_vault(&corrupt));
        assert_eq!(corrupt.get(crate::storage::VAULT_FILE).unwrap(), b"corrupt");
    }

    #[test]
    fn item_copy_queue_cancels_on_lost_access_or_close() {
        let mut state = State::default();
        for (mode, level) in [(mod_api::GameMode::Creative, None), (mod_api::GameMode::Survival, Some(4))] {
            state.pending_item_copies.push("/give @s stone 1".into());
            let snap = Snapshot { in_world: true, gamemode: Some(mode), permission_level: level, ..Default::default() };
            drain_item_copies(&mut TitleHost, &mut state, &snap);
            assert!(state.pending_item_copies.is_empty());
        }
        state.pending_item_copies.push("/give @s stone 1".into());
        screen_closed(&mut state);
        assert!(state.pending_item_copies.is_empty());
    }

    #[test]
    fn title_palette_dispatches_settings_and_binds_without_world_services() {
        let mut state = State::default();
        open_palette(&TitleHost, &mut state, true, None);
        state.palette.paste("setting:hotkey");
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
        while state.palette.results.is_empty() {
            assert!(std::time::Instant::now() < deadline);
            state.palette.poll_search();
            std::thread::yield_now();
        }
        let action = state.palette.key("key.keyboard.enter", 0);
        queue_palette_action(&TitleHost, &mut state, action);
        let View::Utility(ScreenInstance::Settings(screen)) = &mut state.view else { panic!("expected settings") };
        assert!(screen.recording);
        screen.key("key.keyboard.k", 2);
        assert!(screen.pending_binding.is_some());
        drain_utility_tick(&mut TitleHost, &mut state);
        assert!(matches!(&state.view, View::Utility(ScreenInstance::Settings(s)) if s.pending_binding.is_none()));
        assert!(state.overlay);
    }

    #[derive(Default)]
    struct SettingsHost {
        values: std::cell::RefCell<std::collections::HashMap<String, String>>,
        writes: std::cell::RefCell<Vec<(String, String)>>,
    }
    impl mod_api::Host for SettingsHost {}
    impl mod_api::prelude::ConfigHost for SettingsHost {
        fn set_setting(&self, owner: &str, key: &str, value: &str) {
            assert_eq!(owner, MOD_ID);
            self.values.borrow_mut().insert(key.into(), value.into());
            self.writes.borrow_mut().push((key.into(), value.into()));
        }
    }
    mod_api::impl_host_areas!(SettingsHost, except(config));
    impl mod_api::ClientHost for SettingsHost {}
    impl mod_api::prelude::ConfigClientHost for SettingsHost {
        fn setting_bool(&self, key: &str) -> Option<bool> { self.values.borrow().get(key)?.parse().ok() }
        fn setting_f64(&self, key: &str) -> Option<f64> { self.values.borrow().get(key)?.parse().ok() }
    }
    impl mod_api::prelude::MenusClientHost for SettingsHost {
        fn local_player(&self) -> Option<mod_api::PlayerRef> {
            Some(mod_api::__private::game::player_ref(mod_api::EntityRef::new(mod_api::WorldEpoch::new(1), 1), 1))
        }
    }
    impl mod_api::prelude::ClientInputClientHost for SettingsHost {
        fn millis(&self) -> u64 { 100 }
    }
    mod_api::impl_client_host_areas!(SettingsHost, except(config, menus, client_input));

    #[test]
    fn inline_settings_persist_registrar_bounds_and_preserve_other_properties() {
        let files = Box::leak(Box::new(MockFiles::new()));
        let host = SettingsHost::default();
        let mut state = State::default();
        state.safe_mode = true;
        let mut mirror = SpotlightSettings::default();
        mirror.recommendations = false;
        mirror.save(files).unwrap();
        for &(id, _, _) in crate::palette_model::SETTINGS {
            if !crate::palette_model::adjustable_setting(id) || crate::palette_model::slider_setting(id) { continue; }
            adjust_palette_setting(&host, &mut state, files, id, 1);
        }
        assert_eq!(host.writes.borrow().len(), 9);
        assert!(SpotlightSettings::load(files).unwrap().replace_command_key);
        assert!(!SpotlightSettings::load(files).unwrap().animations);
        assert!(!SpotlightSettings::load(files).unwrap().recommendations);
        assert!(state.palette.grid_mode);
        assert!(state.safe_mode);
        assert!(matches!(state.view, View::Palette));
        for id in ["setting:palette_size", "setting:animation_speed"] {
            adjust_palette_setting(&host, &mut state, files, id, 1);
            let options = crate::storage::SpotlightOptions::load(files).unwrap();
            assert_eq!(if id == "setting:palette_size" { options.palette_size } else { options.animation_speed }, 105);
            for _ in 0..30 { adjust_palette_setting(&host, &mut state, files, id, -1); }
            let count = host.writes.borrow().len();
            adjust_palette_setting(&host, &mut state, files, id, -1);
            assert_eq!(host.writes.borrow().len(), count);
        }
        assert_eq!(state.palette_scale, 0.5);
        let count = host.writes.borrow().len();
        for (id, direction) in [("setting:hotkey", 1), ("setting:unknown", 1), ("setting:grid", 0)] {
            adjust_palette_setting(&host, &mut state, files, id, direction);
        }
        assert_eq!(host.writes.borrow().len(), count);
        files.put(crate::storage::SETTINGS_FILE, b"corrupt=\\uZZZZ".to_vec());
        adjust_palette_setting(&host, &mut state, files, "setting:grid", 1);
        assert_eq!(host.writes.borrow().len(), count);
    }

    struct SettingsFiles {
        inner: MockFiles,
        saves: std::cell::Cell<usize>,
        fail_after: usize,
        fail_delete: bool,
    }
    impl mod_api::ConfigFiles for SettingsFiles {
        fn read(&self, path: &mod_api::ConfigPath) -> Result<Vec<u8>, mod_api::ConfigFileError> { mod_api::ConfigFiles::read(&self.inner, path) }
        fn write(&self, path: &mod_api::ConfigPath, bytes: &[u8]) -> Result<(), mod_api::ConfigFileError> {
            if self.saves.get() >= self.fail_after { return Err(mod_api::ConfigFileError::Io("disk full".into())); }
            self.saves.set(self.saves.get() + 1);
            mod_api::ConfigFiles::write(&self.inner, path, bytes)
        }
        fn list(&self, path: &mod_api::ConfigPath, after: Option<&str>, limit: u32) -> Result<Vec<mod_api::ConfigEntry>, mod_api::ConfigFileError> { mod_api::ConfigFiles::list(&self.inner, path, after, limit) }
        fn stat(&self, path: &mod_api::ConfigPath) -> Result<Option<mod_api::ConfigStat>, mod_api::ConfigFileError> { mod_api::ConfigFiles::stat(&self.inner, path) }
        fn delete(&self, path: &mod_api::ConfigPath) -> Result<(), mod_api::ConfigFileError> {
            if self.fail_delete { return Err(mod_api::ConfigFileError::Io("cannot delete".into())); }
            mod_api::ConfigFiles::delete(&self.inner, path)
        }
    }

    #[test]
    fn inline_settings_save_failure_and_partial_slider_keep_mirror_registrar_coherent() {
        let files = Box::leak(Box::new(SettingsFiles { inner: MockFiles::new(), saves: Default::default(), fail_after: 2, fail_delete: false }));
        let host = SettingsHost::default();
        let mut state = State::default();
        adjust_palette_setting(&host, &mut state, files, "setting:palette_size", 1);
        assert_eq!(crate::storage::SpotlightOptions::load(files).unwrap().palette_size, 102);
        assert_eq!(settings::percent_value(&host, settings::PALETTE_SIZE), 102);
        assert_eq!(host.writes.borrow().len(), 2);
        adjust_palette_setting(&host, &mut state, files, "setting:animations", 1);
        assert!(settings::animations(&host));
        assert!(SpotlightSettings::load(files).unwrap().animations);
        assert_eq!(host.writes.borrow().len(), 2);
    }

    #[test]
    fn inline_settings_disable_clears_clipboard_cache_even_when_delete_fails() {
        for fail_delete in [false, true] {
            let files = Box::leak(Box::new(SettingsFiles { inner: MockFiles::new(), saves: Default::default(), fail_after: usize::MAX, fail_delete }));
            let host = SettingsHost::default();
            host.values.borrow_mut().insert(settings::RETAIN_CLIPBOARD_HISTORY.into(), "true".into());
            host.values.borrow_mut().insert(settings::RETAIN_CHAT_HISTORY.into(), "true".into());
            let mut state = State::default();
            state.clipboard_history.add(files, true, "private", 1);
            assert_eq!(state.clipboard_history.entries(true).len(), 1);
            adjust_palette_setting(&host, &mut state, files, "setting:clipboard_history", -1);
            assert!(!SpotlightSettings::load(files).unwrap().retain_clipboard_history);
            assert!(!settings::bool_value(&host, settings::RETAIN_CLIPBOARD_HISTORY, true));
            assert!(state.clipboard_history.entries(true).is_empty());
            assert_eq!(files.inner.get("spotlight/clipboard-history.properties").is_some(), fail_delete);
            state.retain_chat_history = true;
            adjust_palette_setting(&host, &mut state, files, "setting:chat_history", -1);
            assert!(!state.retain_chat_history);
            assert!(!crate::storage::SpotlightOptions::load(files).unwrap().retain_chat_history);
        }
    }

    #[test]
    fn inline_settings_title_guard_and_pending_writes_are_not_discarded() {
        let files = Box::leak(Box::new(MockFiles::new()));
        let mut state = State::default();
        adjust_palette_setting(&TitleHost, &mut state, files, "setting:grid", 1);
        assert!(files.get(crate::storage::SETTINGS_FILE).is_none());
        let mut screen = screens::SettingsScreen::new(files, Default::default());
        screen.pending_writes.push((settings::ANIMATIONS, false));
        state.view = View::Utility(ScreenInstance::Settings(screen));
        drain_screen_input(&TitleHost, &mut state);
        assert!(matches!(&state.view, View::Utility(ScreenInstance::Settings(s)) if s.pending_writes.len() == 1));
        let host = SettingsHost::default();
        drain_screen_input(&host, &mut state);
        assert_eq!(&*host.writes.borrow(), &[(settings::ANIMATIONS.into(), "false".into())]);
    }

    #[test]
    fn all_new_routes_resolve() {
        for name in ["mods", "shutdown", "performance", "diagnostics", "report", "inspector", "registry", "components", "keybinds", "translations", "resources", "inventory_search", "death_history", "screenshots", "player_notes", "world_notes", "copy_location_formats", "calculators"] {
            assert!(ScreenKind::from_id(name).is_some(), "{name}");
            assert!(matches!(command_open(name), Some(Open::Utility(_))), "{name}");
        }
        assert!(ScreenKind::from_id("missing").is_none());
        assert!(commands::find("inventory_search").is_some());
    }

    #[test]
    fn title_rejects_world_screens_without_world_services() {
        let mut state = State::default();
        for kind in [ScreenKind::InventorySearch, ScreenKind::Diagnostics(commands::diagnostics::Tool::Registry), ScreenKind::LocalUtilities(screens::local_utilities::LocalUtilitiesTab::World)] {
            open_screen(&mut state, kind, &TitleHost);
            assert!(matches!(state.view, View::Palette));
        }
        open_screen(&mut state, ScreenKind::Diagnostics(commands::diagnostics::Tool::Performance), &TitleHost);
        assert!(matches!(state.view, View::Utility(ScreenInstance::Diagnostics(_))));
        open_screen(&mut state, ScreenKind::LocalUtilities(screens::local_utilities::LocalUtilitiesTab::Calculators), &TitleHost);
        assert!(matches!(state.view, View::Utility(ScreenInstance::LocalUtilities(_))));
        assert!(config_files(&TitleHost).write(&mod_api::ConfigPath::new("test").unwrap(), b"x").is_err());
    }

    #[test]
    fn capture_saves_and_restores_parent() {
        let files = Box::leak(Box::new(MockFiles::new()));
        let mut capture = screens::settings_ui::HotkeyCaptureScreen::new(files, "spotlight:about".into(), "About".into(), false).unwrap();
        assert_eq!(capture.key("key.keyboard.k", 2), ScreenAction::None);
        let action = capture.key("key.keyboard.escape", 0);
        assert_eq!(action, ScreenAction::Back);
        let mut state = State::default();
        state.hotkey_parent = Some(Box::new(View::Game(GameInstance::new(GameKind::Snake))));
        state.view = View::Utility(ScreenInstance::HotkeyCapture(capture));
        apply_screen_action(&TitleHost, &mut state, action);
        assert!(matches!(state.view, View::Game(GameInstance::Snake(_))));
        assert_eq!(crate::storage::CommandSettings::load(files).unwrap().binding("spotlight:about").unwrap().chord, "CTRL+K");
    }

    #[test]
    fn title_tick_no_world_access_and_hotkey_gating() {
        let mut state = State::default();
        let files = MockFiles::new();
        state.command_settings.set_hotkey(&files, "spotlight:about", "K", Default::default()).unwrap();
        assert!(!hotkey_input(&TitleHost, &mut state, "key.keyboard.k", 0, true, false));
        tick(&mut TitleHost, &mut state);
        assert_eq!(screens::vault::archive_menu(&TitleHost), None);
        assert!(state.hotkey_actions.is_empty());
        assert!(take_screen_requests(&mut state).is_empty());
        assert!(!state.booted);
    }

    #[test]
    fn sdk_request_runs_after_state_borrow_and_reports_failure() {
        let state = std::cell::RefCell::new(State::default());
        state.borrow_mut().screen_requests.push(ScreenRequest::OpenPalette);
        let requests = take_screen_requests(&mut state.borrow_mut());
        for request in requests {
            let result = perform_screen_request(&mut TitleHost, request);
            assert_eq!(result, Ok(false));
            screen_request_result(&TitleHost, &mut state.borrow_mut(), result);
        }
        assert!(perform_screen_request(&mut TitleHost, ScreenRequest::OpenChat("/tp".into())).is_err());
        assert!(take_screen_requests(&mut state.borrow_mut()).is_empty());
    }

    #[test]
    fn report_collision_preserves_previous_bytes() {
        let files = MockFiles::new();
        write_report(&files, "first", 10, 1).unwrap();
        assert!(write_report(&files, "second", 10, 1).is_err());
        assert_eq!(files.get("spotlight/reports/report-10-1.txt").unwrap(), b"first");
        assert!(write_report(&MENU_FILES, "report", 10, 2).is_err());
    }

    #[test]
    fn close_clears_deferred_work_but_preserves_shared_index() {
        let mut state = State::default();
        let index = state.inventory_index.clone();
        state.overlay = true;
        state.screen_requests.push(ScreenRequest::DismissOverlay);
        state.hotkey_actions.push(palette::Action::Close);
        state.close_key = Some("key.keyboard.k".into());
        request_close(&mut state);
        assert!(!take_close(&mut state));
        assert!(!state.overlay);
        assert!(state.close_key.is_none());
        assert!(take_screen_requests(&mut state).is_empty());
        assert!(state.hotkey_actions.is_empty());
        assert!(std::rc::Rc::ptr_eq(&index, &state.inventory_index));
    }

    #[test]
    fn palette_input_uses_matching_scaled_coordinates() {
        let mut state = State::default();
        state.overlay = true;
        state.draw_size = Some([1000.0, 600.0]);
        state.palette_scale = 2.0;
        assert_eq!(input_size(&state, [0.0; 4]), [500.0, 300.0]);
        state.view = View::Utility(ScreenInstance::About(screens::AboutScreen::new()));
        assert_eq!(input_size(&state, [0.0; 4]), [1000.0, 600.0]);
    }
}

#[cfg(test)]
mod recommendation_tests {
    use super::recommendation_names;

    #[test]
    fn context_and_opt_out() {
        assert!(recommendation_names(false, "", true, true, true).is_empty());
        assert!(recommendation_names(true, "sword", true, true, true).is_empty());
        assert_eq!(recommendation_names(true, " ", true, true, true),
            vec!["enchants", "unbreakable", "banner_editor", "tasks"]);
        assert!(recommendation_names(true, "", false, false, false).is_empty());
    }
}

#[cfg(test)]
mod chat_coordinator_tests {
    use super::*;

    #[test]
    fn recipe_child_returns_to_original_screen() {
        struct Host;
        impl mod_api::Host for Host {}
        impl mod_api::prelude::RecipesHost for Host {
            fn recipes_of_type(&self, _: &str) -> std::sync::Arc<[mod_api::Recipe]> { std::sync::Arc::default() }
        }
        impl mod_api::prelude::ItemsHost for Host {
            fn item_key(&self, _: &mod_api::Identifier) -> Option<mod_api::ItemKey> { None }
        }
        mod_api::impl_host_areas!(Host, except(recipes, items));
        impl mod_api::ClientHost for Host {}
        impl mod_api::prelude::MenusClientHost for Host {
            fn local_player(&self) -> Option<mod_api::PlayerRef> { None }
        }
        mod_api::impl_client_host_areas!(Host, except(menus));
        let host = Host;
        let mut state = State::default();
        let parent = screens::recipes::RecipesScreen::new(&host);
        state.view = View::Utility(ScreenInstance::Recipes(parent));
        let View::Utility(ScreenInstance::Recipes(parent)) = std::mem::replace(&mut state.view, View::Palette) else { panic!("expected recipes") };
        state.recipe_parent = Some(parent);
        state.view = View::Utility(ScreenInstance::Enchants(screens::enchants::EnchantsScreen::new(&Snapshot::default(), vec![])));
        apply_screen_action(&host, &mut state, ScreenAction::Back);
        assert!(matches!(state.view, View::Utility(ScreenInstance::Recipes(_))));
        assert!(state.recipe_parent.is_none());
    }

    #[test]
    fn current_song_has_its_own_route_and_metadata() {
        assert!(matches!(command_open("current_song"), Some(Open::Utility(ScreenKind::CurrentSong))));
        assert!(matches!(command_open("music_player"), Some(Open::Utility(ScreenKind::Music))));
        let mut player = MusicPlayer::new();
        let id = player.tracks()[0].id.clone();
        assert!(player.select(&id));
        assert!(now_playing(&player).is_none());
    }

    #[test]
    fn palette_screen_routes_have_catalog_entries() {
        for (name, expected) in [("macros", ScreenKind::Macros), ("item_archive", ScreenKind::Vault), ("chat", ScreenKind::Chat), ("emoji", ScreenKind::Emoji), ("recipes", ScreenKind::Recipes), ("smelt_time", ScreenKind::SmeltTime)] {
            assert!(commands::find(name).is_some());
            assert!(matches!(command_open(name), Some(Open::Utility(kind)) if kind == expected));
        }
    }

    #[test]
    fn search_id_validation_and_access() {
        assert!(valid_search_id("stone"));
        assert!(valid_search_id("mod:some/path"));
        for id in ["", ":stone", "minecraft:", "A", "a:b:c", "#minecraft:stone", "a b"] {
            assert!(!valid_search_id(id), "{id}");
        }
        let mut snap = Snapshot::default();
        for name in ["find_blocks", "find_entities"] {
            let def = commands::find(name).unwrap();
            assert!(commands::unavailable_reason(def, &snap).is_some());
            snap.in_world = true;
            assert!(commands::unavailable_reason(def, &snap).is_none());
            snap.in_world = false;
        }
    }

    #[test]
    fn emoji_clipboard_reports_failure() {
        assert_eq!(emoji_clipboard_result("🔥", |text| text == "🔥"), Ok(()));
        assert_eq!(emoji_clipboard_result("🔥", |_| false), Err("Clipboard unavailable; emoji not copied"));
    }

    #[test]
    fn disconnect_discards_screen_and_pending_send() {
        let mut state = State::default();
        state.view = View::Utility(ScreenInstance::Chat(screens::chat::ChatScreen::new(&state.history)));
        state.pending_chat_send = true;
        state.chat_scope = Some((1, "server".into()));
        let session = state.session_id;
        disconnect(&mut state);
        assert!(matches!(state.view, View::Palette));
        assert!(!state.pending_chat_send);
        assert!(state.chat_scope.is_none());
        assert_ne!(state.session_id, session);
        assert!(state.history.requires_plaintext_confirmation(2));
    }

    #[test]
    fn reconnect_requires_plaintext_confirmation_even_for_unknown_targets() {
        let mut history = ChatHistory::new();
        history.disconnect();
        history.join(1, "server", false);
        assert!(history.requires_plaintext_confirmation(42));
        assert!(history.requires_plaintext_confirmation(0));
    }
}

/// `/msg <name> <text>` (and tell/w aliases) → (target, text).
fn parse_dm(msg: &str) -> Option<(&str, &str)> {
    let rest = msg
        .strip_prefix("/msg ")
        .or_else(|| msg.strip_prefix("/tell "))
        .or_else(|| msg.strip_prefix("/w "))?;
    let mut parts = rest.splitn(2, ' ');
    let target = parts.next()?;
    let text = parts.next()?;
    if target.is_empty() || text.is_empty() {
        return None;
    }
    Some((target, text))
}

pub fn disconnect(st: &mut State) {
    screen_closed(st);
    if let View::Utility(ScreenInstance::Heads(h)) = &mut st.view { h.sync_server(Err("Join a world first".into())); }
    st.palette.cancel_search();
    st.history.disconnect_with_retention(st.retain_chat_history);
    st.inventory_active = false;
    st.vault_files = None;
    st.archive_capture.resume();
    st.inventory_index.borrow_mut().disconnect();
    let _ = st.death_recorder.observe(None, None, None, None, crate::utilities::now_millis());
    st.keyring = KeyRing::new();
    st.fetcher = ProfileFetcher::new();
    st.session_id = st.session_id.wrapping_add(1);
    st.chat_scope = None;
    st.pending_chat_send = false;
    st.search = None;
    if matches!(st.view, View::Utility(ScreenInstance::Chat(_) | ScreenInstance::Find(_))) { st.view = View::Palette; }
}

pub fn stopping(st: &mut State) {
    screen_closed(st);
    st.inventory_index.borrow_mut().disconnect();
    st.history.client_stopping();
    st.pending_chat_send = false;
    st.chat_scope = None;
    st.search = None;
    if matches!(st.view, View::Utility(ScreenInstance::Chat(_) | ScreenInstance::Find(_))) { st.view = View::Palette; }
}

// ---------------------------------------------------------------------------
// Palette clock formatting
// ---------------------------------------------------------------------------

/// Minecraft day-time ticks → HH:MM (0 ticks = 06:00).
fn mc_clock(day_time: i64) -> String {
    let t = day_time.rem_euclid(24000);
    let hours = (t / 1000 + 6) % 24;
    let minutes = (t % 1000) * 60 / 1000;
    format!("{hours:02}:{minutes:02}")
}

fn irl_clock() -> String {
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    #[cfg(unix)]
    {
        let timestamp = secs as libc::time_t;
        let mut tm = std::mem::MaybeUninit::uninit();
        // SAFETY: localtime_r writes a complete tm on success; both pointers live through the call.
        if !unsafe { libc::localtime_r(&timestamp, tm.as_mut_ptr()) }.is_null() {
            let tm = unsafe { tm.assume_init() };
            return format!("{:02}:{:02}:{:02}", tm.tm_hour, tm.tm_min, tm.tm_sec);
        }
    }
    let hours = (secs / 3600) % 24;
    let minutes = (secs / 60) % 60;
    format!("{hours:02}:{minutes:02}:{:02}", secs % 60)
}
