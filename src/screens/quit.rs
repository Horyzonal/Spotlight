//! Native quit confirmation. Coordinator drains `pending_quit` with
//! `std::mem::take`, calls `host.request_client_quit()` (native only), then
//! `quit_result(queued)`, or call `drain_host_quit(host)` to do both safely.
//! Never close the parent before a failed request. False is a refusal, not success.
use crate::screens::{
    MUTED, ScreenAction, button, button_row, draw_panel, fit, in_rect, panel_rect, screen_bg, title,
};

pub struct QuitScreen {
    confirm: bool,
    supported: bool,
    requested: bool,
    status: String,
    pub pending_quit: bool,
}
impl QuitScreen {
    pub fn new() -> Self {
        Self::with_support(!cfg!(target_arch = "wasm32"))
    }
    pub fn with_support(supported: bool) -> Self {
        let supported = supported && !cfg!(target_arch = "wasm32");
        Self {
            confirm: false,
            supported,
            requested: false,
            pending_quit: false,
            status: if supported {
                "Minecraft will close using its normal save/shutdown path."
            } else {
                "Quit unavailable: native client required; wasm cannot quit."
            }
            .into(),
        }
    }
    pub fn quit_result(&mut self, queued: bool) {
        self.pending_quit = false;
        self.status = if queued {
            "Quit requested; waiting for normal shutdown."
        } else {
            "Quit not queued: headless/guest client, unavailable services or shutdown already in progress."
        }
        .into();
        // A retry must select Quit again, never auto-confirm a held Enter key.
        self.requested = queued;
        self.confirm = false;
    }
    /// Native ClientSetup action; never invoke the unsupported wasm import.
    /// Some(false) retains the screen with refusal feedback; None means no intent.
    pub fn drain_host_quit(&mut self, host: &dyn mod_api::ClientHost) -> Option<bool> {
        if !std::mem::take(&mut self.pending_quit) {
            return None;
        }
        #[cfg(not(target_arch = "wasm32"))]
        let queued = host.request_client_quit();
        #[cfg(target_arch = "wasm32")]
        let queued = {
            let _ = host;
            false
        };
        self.quit_result(queued);
        Some(queued)
    }
    fn cancel(&mut self) -> ScreenAction {
        self.pending_quit = false;
        self.confirm = false;
        ScreenAction::Back
    }
    fn activate(&mut self) -> ScreenAction {
        if !self.confirm {
            return self.cancel();
        }
        if self.supported && !self.requested {
            self.requested = true;
            self.pending_quit = true;
            self.status = "Quit request pending; waiting for the native client.".into();
        }
        ScreenAction::None
    }
    pub fn key(&mut self, key: &str, _modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => self.cancel(),
            "key.keyboard.left" | "key.keyboard.home" => {
                self.confirm = false;
                ScreenAction::None
            }
            "key.keyboard.right" | "key.keyboard.end" => {
                self.confirm = self.supported && !self.requested;
                ScreenAction::None
            }
            "key.keyboard.tab" => {
                self.confirm = !self.confirm && self.supported && !self.requested;
                ScreenAction::None
            }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" | "key.keyboard.space" => {
                self.activate()
            }
            _ => ScreenAction::None,
        }
    }
    pub fn ch(&mut self, _c: char) {}
    pub fn scroll(&mut self, _delta: f64) {}
    fn panel(size: [f32; 2]) -> [f32; 4] {
        panel_rect(size, 520.0, 130.0)
    }
    fn buttons(panel: [f32; 4]) -> [f32; 4] {
        [
            panel[0] + 8.0,
            panel[1] + panel[3] - 32.0,
            (panel[2] - 16.0).max(0.0),
            24.0,
        ]
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        let row = Self::buttons(Self::panel(size));
        for i in 0..2 {
            if in_rect(mouse, button_row(row, 2, i)) {
                if i == 1 && (!self.supported || self.requested) {
                    return ScreenAction::None;
                }
                self.confirm = i == 1;
                return self.activate();
            }
        }
        ScreenAction::None
    }
    pub fn draw(
        &self,
        d: &mut dyn mod_api::DrawContext,
        size: [f32; 2],
        mouse: [f32; 2],
        _now_ms: u64,
    ) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = Self::panel(size);
        draw_panel(d, panel);
        title(d, panel, "Quit Minecraft?");
        let text = fit(d, &self.status, (panel[2] - 16.0).max(0.0));
        d.text(&text, [panel[0] + 8.0, panel[1] + 38.0], MUTED, false);
        let row = Self::buttons(panel);
        button(
            d,
            button_row(row, 2, 0),
            "Cancel",
            mouse,
            !self.confirm,
            true,
        );
        button(
            d,
            button_row(row, 2, 1),
            "Quit Minecraft",
            mouse,
            self.confirm,
            self.supported && !self.requested,
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cancel_default_escape_and_unsupported_never_quit() {
        let mut s = QuitScreen::new();
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Back);
        assert_eq!(s.key("key.keyboard.escape", 0), ScreenAction::Back);
        assert!(!s.pending_quit);
        let mut s = QuitScreen::with_support(false);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert!(!s.pending_quit);
    }
    #[test]
    fn confirmed_request_once_failure_requires_reselection() {
        let mut s = QuitScreen::with_support(true);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert!(std::mem::take(&mut s.pending_quit));
        s.key("key.keyboard.enter", 0);
        assert!(!s.pending_quit);
        s.quit_result(false);
        assert_eq!(s.key("key.keyboard.enter", 0), ScreenAction::Back);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert!(s.pending_quit);
        s.quit_result(true);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert!(!s.pending_quit);
    }
    struct QuitHost {
        queued: bool,
        calls: std::cell::Cell<usize>,
    }
    impl mod_api::Host for QuitHost {}
    mod_api::impl_host_areas!(QuitHost);
    impl mod_api::ClientHost for QuitHost {}
    impl mod_api::prelude::ScreensClientHost for QuitHost {
        fn request_client_quit(&self) -> bool {
            self.calls.set(self.calls.get() + 1);
            self.queued
        }
    }
    mod_api::impl_client_host_areas!(QuitHost, except(screens));

    #[test]
    #[cfg(not(target_arch = "wasm32"))]
    fn native_adapter_reports_refusal_allows_retry_and_never_repeats_success() {
        let mut host = QuitHost {
            queued: false,
            calls: std::cell::Cell::new(0),
        };
        let mut s = QuitScreen::new();
        assert_eq!(s.drain_host_quit(&host), None);
        assert_eq!(host.calls.get(), 0);
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.drain_host_quit(&host), Some(false));
        assert_eq!(host.calls.get(), 1);
        assert!(!s.requested);
        assert!(!s.confirm);
        assert!(s.status.contains("not queued"));
        assert_eq!(s.drain_host_quit(&host), None);
        host.queued = true;
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.drain_host_quit(&host), Some(true));
        s.key("key.keyboard.right", 0);
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.drain_host_quit(&host), None);
        assert_eq!(host.calls.get(), 2);
    }

    #[test]
    fn cancelling_before_drain_revokes_pending_request() {
        for key in ["key.keyboard.escape", "key.keyboard.enter"] {
            let mut s = QuitScreen::with_support(true);
            s.key("key.keyboard.right", 0);
            s.key("key.keyboard.enter", 0);
            assert!(s.pending_quit);
            if key == "key.keyboard.enter" {
                s.key("key.keyboard.left", 0);
            }
            assert_eq!(s.key(key, 0), ScreenAction::Back);
            assert!(!s.pending_quit);
        }
    }

    #[test]
    fn pointer_and_draw() {
        let size = [800.0, 600.0];
        let mut s = QuitScreen::with_support(true);
        let row = QuitScreen::buttons(QuitScreen::panel(size));
        assert_eq!(
            s.click([row[0] + 1.0, row[1] + 1.0], size),
            ScreenAction::Back
        );
        let quit = button_row(row, 2, 1);
        s.click([quit[0] + 1.0, quit[1] + 1.0], size);
        assert!(s.pending_quit);
        let mut draw = crate::screens::mock::MockDraw::default();
        s.draw(&mut draw, size, [0.0; 2], 0);
        assert!(draw.texts.iter().any(|(t, _, _)| t == "Quit Minecraft?"));
    }
}
