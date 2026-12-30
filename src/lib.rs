//! Spotlight for Horizon: command palette, client commands, custom toasts,
//! mini-games, the 18 storage/utility screens, music, encrypted chat and heads.
//!
//! Input hooks get `&dyn ClientHost`; actions needing `&mut` (send_chat,
//! open_chat, screen close, look rotation) are queued and drained in
//! `client_tick_post`. The view state machine and all glue live in `app`.

use std::cell::RefCell;

use mod_api::{
    ClientChatEvent, ClientChatReceivedEvent, ClientDisconnectingEvent, ClientHost,
    ClientSetupEvent, ClientStoppingEvent, ClientTickPostEvent, Flow, GuiLayer, GuiLayerDrawEvent,
    GuiLayerPlacement, Hooks, KeyRegistration, MusicEvent, RegisterGuiLayersEvent,
    RegistrationContext, Registrar, ScreenCharTypedPreEvent, ScreenKeyPressedPreEvent,
    ScreenKeyPressedPostEvent, ScreenClosingEvent,
    ScreenKeyReleasedPreEvent, ScreenMouseButtonPressedPreEvent, ScreenMouseButtonReleasedPreEvent, ScreenMouseDraggedPreEvent, ScreenMouseScrolledPreEvent, ScreenRenderPostEvent,
    Identifier, RegisterTextureAtlasesEvent, TextureAtlasRegistration,
};

mod embedded;
mod app;
mod calculator;
mod chat;
mod clipboard;
mod commands;
mod crypto;
mod custom_commands;
mod fuzzy;
mod games;
mod heads;
mod inventory_index;
mod music;
mod palette;
mod palette_model;
mod permissions;
mod screens;
mod search_worker;
mod settings;
mod storage;
mod themes;
mod toast;
mod utilities;
mod world;

use app::{State, MOD_ID};

const TOAST_LAYER: &str = "spotlight:toasts";

// `Mutex<State>` would be `!Sync` and fail `Hooks: Send + Sync`. Every client hook
// that touches state (tick/render/input/music/chat/gui) runs on the single client
// thread, so a thread-local `RefCell` is sound and keeps `Mod` a unit `Send+Sync`
// type. Worker threads (profile fetch / keygen) never touch STATE; they hand
// results back through channels drained on the client thread.
thread_local! {
    static STATE: RefCell<State> = RefCell::new(State::default());
}

#[derive(Default)]
struct Mod;

impl Mod {
    fn own_screen(host: &dyn ClientHost) -> bool {
        STATE.with(|s| app::owns_input(host, &s.borrow()))
    }
}

#[mod_api::horizon_mod]
impl Hooks for Mod {
    fn register(&self, r: &mut dyn Registrar, _cx: &RegistrationContext) {
        r.register_key_mapping(KeyRegistration::new("palette", "key.keyboard.grave.accent"));
        for spec in settings::specs() {
            let _ = r.register_setting(spec);
        }
    }

    fn register_gui_layers(&self, _cx: &RegistrationContext, event: &mut RegisterGuiLayersEvent<'_>) {
        event.layers.push(GuiLayer {
            id: TOAST_LAYER.to_string(),
            placement: GuiLayerPlacement::AboveAll,
        });
    }

    fn register_texture_atlases(&self, _cx: &RegistrationContext, event: &mut RegisterTextureAtlasesEvent<'_>) {
        // pfp stitched into GUI atlas `spotlight:pfp`; about.rs draws sprite_name(spotlight:gui/pfp).
        event.atlases.push(TextureAtlasRegistration {
            atlas: Identifier::parse("spotlight:pfp").expect("valid atlas id"),
            definition: Identifier::parse("spotlight:pfp").expect("valid definition id"),
        });
    }

    fn client_setup(&self, host: &mut dyn ClientHost, _event: &mut ClientSetupEvent) {
        if let Ok(values) = serde_json::from_str::<std::collections::BTreeMap<String, String>>(crate::embedded::EN_US) {
            let entries: Vec<_> = values.into_iter().collect();
            let _ = host.set_translations("en_us", &entries);
        }
        // Storage/settings/heads caches and the chat keypair boot lazily on the
        // first in-world tick: `config_files` is WorldOnly, so reads at setup
        // (title screen, no world) would fail. See app::tick -> boot.
    }

    fn client_tick_post(&self, host: &mut dyn ClientHost, _event: &mut ClientTickPostEvent) {
        STATE.with(|s| app::tick(host, &mut s.borrow_mut()));
        // Screen transitions may synchronously dispatch lifecycle hooks; release STATE first.
        let requests = STATE.with(|s| app::take_screen_requests(&mut s.borrow_mut()));
        for request in requests {
            let result = app::perform_screen_request(host, request);
            STATE.with(|s| app::screen_request_result(host, &mut s.borrow_mut(), result));
        }
        if STATE.with(|s| app::take_close(&mut s.borrow_mut())) {
            host.mod_screen_close(MOD_ID);
        }
        if !Self::own_screen(host) && host.consume_click(MOD_ID, "palette") && host.mod_screen_open(MOD_ID) {
            STATE.with(|s| app::open_palette(host, &mut s.borrow_mut(), false, None));
        }
    }

    fn right_click_block(&self, host: mod_api::HostSide, event: &mut mod_api::RightClickBlockEvent<'_>) -> Flow {
        if let mod_api::HostSide::Client(host) = host {
            STATE.with(|s| app::note_block_interaction(host, &mut s.borrow_mut(), event.click.pos));
        }
        Flow::Continue
    }

    fn entity_interact(&self, host: mod_api::HostSide, _event: &mut mod_api::EntityInteractEvent<'_>) -> Option<mod_api::InteractionResult> {
        if matches!(host, mod_api::HostSide::Client(_)) {
            STATE.with(|s| app::cancel_inventory_interaction(&mut s.borrow_mut()));
        }
        None
    }

    fn tags_updated(&self, host: mod_api::HostSide, _event: &mut mod_api::TagsUpdatedEvent) {
        if matches!(host, mod_api::HostSide::Client(_)) {
            STATE.with(|s| app::request_item_metadata_refresh(&mut s.borrow_mut()));
        }
    }

    fn client_resources_reloaded(&self, _host: &mut dyn ClientHost, _event: &mut mod_api::ClientResourcesReloadedEvent) {
        STATE.with(|s| app::request_item_metadata_refresh(&mut s.borrow_mut()));
    }

    fn input_key(&self, host: &mut dyn ClientHost, event: &mut mod_api::InputKeyEvent<'_>) {
        // Screens already dispatch in their cancellable pre-hooks. Gameplay taps can
        // begin and end between ticks, so polling alone loses ordered chords.
        if host.current_screen().is_some() || host.local_player().is_none() || event.action == mod_api::KeyAction::Repeat {
            return;
        }
        STATE.with(|s| {
            app::hotkey_input(host, &mut s.borrow_mut(), event.key, event.modifiers, event.action == mod_api::KeyAction::Press, false);
        });
    }

    fn screen_key_pressed_post(&self, host: &dyn ClientHost, event: &mut ScreenKeyPressedPostEvent<'_>) -> Flow {
        if event.repeat || Self::own_screen(host) || !host.key_mapping_matches(MOD_ID, "palette", event.key, event.modifiers) {
            return Flow::Continue;
        }
        STATE.with(|s| app::open_palette(host, &mut s.borrow_mut(), true, Some(event.key)));
        Flow::Cancel
    }

    fn screen_closing(&self, _host: &dyn ClientHost, _event: &mut ScreenClosingEvent<'_>) {
        STATE.with(|s| app::screen_closed(&mut s.borrow_mut()));
    }

    fn screen_render_post(&self, host: &dyn ClientHost, event: &mut ScreenRenderPostEvent<'_>) {
        if !Self::own_screen(host) {
            return;
        }
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            app::draw_view(host, &mut st, event);
        });
    }

    fn screen_key_pressed_pre(&self, host: &dyn ClientHost, event: &mut ScreenKeyPressedPreEvent<'_>) -> Flow {
        let owned = Self::own_screen(host);
        if STATE.with(|s| app::hotkey_input(host, &mut s.borrow_mut(), event.key, event.modifiers, true, event.repeat)) {
            return Flow::Cancel;
        }
        if !owned {
            return Flow::Continue;
        }
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            if st.opening_key.as_deref() == Some(event.key) && event.repeat {
                st.suppress_open_char = true;
                return;
            }
            st.opening_key = None;
            st.suppress_open_char = false;
            app::on_key(host, &mut st, event);
        });
        // Cancel every key while Spotlight owns input: stops Escape-close, focus
        // moves and hotbar keys; chars still arrive via screen_char_typed_pre.
        Flow::Cancel
    }

    fn screen_key_released_pre(&self, host: &dyn ClientHost, event: &mut ScreenKeyReleasedPreEvent<'_>) -> Flow {
        let owned = Self::own_screen(host);
        let cancel = STATE.with(|s| {
            let mut st = s.borrow_mut();
            let cancel = app::hotkey_input(host, &mut st, event.key, event.modifiers, false, false);
            if owned { app::on_key_release_with_modifiers(&mut st, event.key, event.modifiers); }
            cancel
        });
        if owned || cancel { Flow::Cancel } else { Flow::Continue }
    }

    fn screen_char_typed_pre(&self, host: &dyn ClientHost, event: &mut ScreenCharTypedPreEvent<'_>) -> Flow {
        if !Self::own_screen(host) {
            return Flow::Continue;
        }
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            app::on_ch(host, &mut st, event);
        });
        Flow::Cancel
    }

    fn screen_mouse_button_pressed_pre(&self, host: &dyn ClientHost, event: &mut ScreenMouseButtonPressedPreEvent<'_>) -> Flow {
        if !Self::own_screen(host) {
            return Flow::Continue;
        }
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            app::on_click(host, &mut st, event);
        });
        Flow::Cancel
    }

    fn screen_mouse_dragged_pre(&self, host: &dyn ClientHost, event: &mut ScreenMouseDraggedPreEvent<'_>) -> Flow {
        if !Self::own_screen(host) { return Flow::Continue; }
        STATE.with(|s| app::on_drag(&mut s.borrow_mut(), event));
        Flow::Cancel
    }

    fn screen_mouse_button_released_pre(&self, host: &dyn ClientHost, event: &mut ScreenMouseButtonReleasedPreEvent<'_>) -> Flow {
        if !Self::own_screen(host) { return Flow::Continue; }
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            app::on_release(&mut st, event);
            app::drain_release_input(host, &mut st);
        });
        Flow::Cancel
    }

    fn screen_mouse_scrolled_pre(&self, host: &dyn ClientHost, event: &mut ScreenMouseScrolledPreEvent<'_>) -> Flow {
        if !Self::own_screen(host) {
            return Flow::Continue;
        }
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            app::on_scroll(host, &mut st, event);
        });
        Flow::Cancel
    }

    fn gui_layer_draw(&self, host: &dyn ClientHost, event: &mut GuiLayerDrawEvent<'_>) {
        if event.layer == TOAST_LAYER {
            STATE.with(|s| {
                let mut st = s.borrow_mut();
                st.toasts.set_animation_settings(settings::animations(host), settings::percent_value(host, settings::ANIMATION_SPEED) as u32);
                st.toasts.draw(event.draw, host.millis());
            });
        }
    }

    fn music(&self, _host: &dyn ClientHost, event: &mut MusicEvent<'_>) {
        STATE.with(|s| {
            let st = s.borrow();
            app::music_hook(&st, event);
        });
    }

    fn client_chat_received(&self, host: &mut dyn ClientHost, event: &mut ClientChatReceivedEvent<'_>) -> Flow {
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            app::chat_received(host, &mut st, event)
        })
    }

    fn client_chat(&self, host: &mut dyn ClientHost, event: &mut ClientChatEvent<'_>) -> Flow {
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            app::chat_send(host, &mut st, event)
        })
    }

    fn client_disconnecting(&self, _host: &dyn ClientHost, _event: &mut ClientDisconnectingEvent) {
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            app::disconnect(&mut st);
        });
    }

    fn client_stopping(&self, _host: &mut dyn ClientHost, _event: &mut ClientStoppingEvent) {
        STATE.with(|s| {
            let mut st = s.borrow_mut();
            app::stopping(&mut st);
        });
    }
}
