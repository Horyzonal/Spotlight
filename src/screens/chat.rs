//! Chat screen. Coordinator owns history, connection state and host writes.
//! Call `refresh` after history changes; prepare and drain sends in the coordinator.
//! Send only after rechecking connection, recipient and encryption mode. On host
//! success call `sent`; on failure leave the draft intact. Clear this screen on
//! disconnect/account or server change so drafts never cross security scopes.

use std::collections::BTreeMap;

use super::{List, Row, ScreenAction, draw_panel, list_panel, screen_bg, title};
use crate::chat::{self, ChatHistory, ChatMode, Recipient};
use rsa::RsaPublicKey;

/// Fully prepared host payload. `command` is true for `/msg` commands.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SendIntent {
    pub conversation: Option<u128>,
    pub text: String,
    pub payload: String,
    pub command: bool,
    pub mode: Option<ChatMode>,
}

pub struct ChatScreen {
    selected: Option<u128>,
    drafts: BTreeMap<Option<u128>, String>,
    list: List,
    conversations: Vec<u128>,
    confirming: Option<u128>,
    pub pending_send: Option<SendIntent>,
    pub error: Option<String>,
}

impl ChatScreen {
    pub fn new(history: &ChatHistory) -> Self {
        let selected = history
            .last_chat()
            .filter(|id| history.conversation(*id).is_some());
        let mut screen = Self {
            selected,
            drafts: BTreeMap::new(),
            list: List::new(vec![]),
            conversations: vec![],
            confirming: None,
            pending_send: None,
            error: None,
        };
        screen.refresh(history);
        screen
    }

    pub fn selected(&self) -> Option<u128> {
        self.selected
    }
    pub fn draft(&self) -> &str {
        self.drafts
            .get(&self.selected)
            .map(String::as_str)
            .unwrap_or("")
    }

    pub fn select(&mut self, history: &mut ChatHistory, id: Option<u128>) {
        if id.is_some_and(|id| history.conversation(id).is_none()) {
            return;
        }
        self.selected = id;
        history.remember_chat(id);
        self.confirming = None;
        self.error = None;
        self.refresh(history);
    }

    pub fn refresh(&mut self, history: &ChatHistory) {
        if self
            .selected
            .is_some_and(|id| history.conversation(id).is_none())
        {
            self.selected = None;
            self.confirming = None;
        }
        self.conversations = history.conversations().iter().map(|c| c.id).collect();
        let mut rows = vec![Row::Buttons(vec!["Public".into(), "Back".into()])];
        for c in history.conversations() {
            rows.push(Row::Buttons(vec![format!(
                "{}{}",
                if self.selected == Some(c.id) {
                    "* "
                } else {
                    ""
                },
                c.name
            )]));
        }
        if let Some(id) = self.selected {
            let mode = match history.encryption_mode(id) {
                None => "Plaintext",
                Some(ChatMode::Cc) => "CC encrypted",
                Some(ChatMode::Spotlight) => "Spotlight encrypted",
            };
            rows.push(Row::Buttons(vec![format!("Mode: {mode}")]));
            if self.confirming == Some(id) && history.requires_plaintext_confirmation(id) {
                rows.push(Row::Label(
                    "After reconnect, send plaintext to this player?".into(),
                ));
                rows.push(Row::Buttons(vec![
                    "Confirm plaintext".into(),
                    "Cancel".into(),
                ]));
            }
        }
        for m in history.messages(self.selected) {
            let sender = m
                .sender
                .as_ref()
                .map(|(_, name)| name.as_str())
                .unwrap_or("System");
            rows.push(Row::Label(format!(
                "{}{}: {}",
                if m.encrypted { "[encrypted] " } else { "" },
                sender,
                m.text
            )));
        }
        rows.push(Row::Label(format!("Message: {}", self.draft())));
        if let Some(error) = &self.error {
            rows.push(Row::Label(error.clone()));
        }
        rows.push(Row::Buttons(vec!["Send".into()]));
        self.list.set_rows(rows);
    }

    /// Prepare a send; never falls back to plaintext if encryption fails.
    /// `connected` and `recipient` must reflect the current authenticated session.
    pub fn send(
        &mut self,
        history: &ChatHistory,
        connected: bool,
        local_uuid: u128,
        recipient: Option<&Recipient>,
        own_public: &RsaPublicKey,
    ) {
        if self.pending_send.is_some() {
            return;
        }
        let text = self.draft().to_owned();
        if text.trim().is_empty() {
            return;
        }
        let result = (|| -> Result<SendIntent, String> {
            if !connected {
                return Err("Not connected".into());
            }
            if text.chars().any(char::is_control) {
                return Err("Message contains control characters".into());
            }
            match self.selected {
                None => {
                    if text.starts_with('/') {
                        return Err("Commands cannot be sent from chat".into());
                    }
                    if text.encode_utf16().count() > 256 {
                        return Err("Message is too long".into());
                    }
                    Ok(SendIntent {
                        conversation: None,
                        payload: text.clone(),
                        text,
                        command: false,
                        mode: None,
                    })
                }
                Some(id) => {
                    let r = recipient
                        .filter(|r| r.uuid == id)
                        .ok_or("Recipient is offline")?;
                    chat::require_player_name(&r.name).map_err(|e| e.to_string())?;
                    let mode = history.encryption_mode(id);
                    let payload = if let Some(mode) = mode {
                        if let Some(reason) =
                            chat::unavailable(local_uuid, id, true, r.key.is_some())
                        {
                            return Err(reason.into());
                        }
                        chat::prepare_send(local_uuid, r, &text, mode, own_public)
                            .map_err(|e| e.to_string())?
                    } else {
                        if history.requires_plaintext_confirmation(id) {
                            return Err("Confirm plaintext after reconnect before sending".into());
                        }
                        let command = format!("msg {} {}", r.name, text);
                        if command.encode_utf16().count() > 256 {
                            return Err("Message is too long".into());
                        }
                        command
                    };
                    Ok(SendIntent {
                        conversation: Some(id),
                        text,
                        payload,
                        command: true,
                        mode,
                    })
                }
            }
        })();
        match result {
            Ok(intent) => {
                self.error = None;
                self.pending_send = Some(intent);
            }
            Err(error) => {
                if self.selected.is_some()
                    && history.requires_plaintext_confirmation(self.selected.unwrap())
                    && history.encryption_mode(self.selected.unwrap()).is_none()
                {
                    self.confirming = self.selected;
                    // Keep the former Send selection from becoming Confirm on refresh.
                    self.list.sel = 0;
                }
                self.error = Some(error);
            }
        }
        self.refresh(history);
    }

    /// Call only after host accepted this exact intent and history was updated.
    pub fn sent(&mut self, intent: &SendIntent, history: &ChatHistory) {
        if self
            .drafts
            .get(&intent.conversation)
            .is_some_and(|draft| draft == &intent.text)
        {
            self.drafts.remove(&intent.conversation);
        }
        self.refresh(history);
    }

    fn activate(&mut self, action: usize, history: &mut ChatHistory) -> ScreenAction {
        let n = self.conversations.len();
        match action {
            0 => self.select(history, None),
            1 => return ScreenAction::Back,
            a if a < n + 2 => self.select(history, Some(self.conversations[a - 2])),
            a if self.selected.is_some() && a == n + 2 => {
                history.cycle_encryption(self.selected.unwrap());
                self.confirming = None;
                self.refresh(history);
            }
            a if self.selected.is_some()
                && self.confirming == self.selected
                && history.requires_plaintext_confirmation(self.selected.unwrap())
                && a == n + 3 =>
            {
                history.confirm_plaintext(self.selected.unwrap());
                self.confirming = None;
                self.refresh(history);
            }
            a if self.selected.is_some()
                && self.confirming == self.selected
                && history.requires_plaintext_confirmation(self.selected.unwrap())
                && a == n + 4 =>
            {
                self.confirming = None;
                self.refresh(history);
            }
            _ => return ScreenAction::Open("chat_send"),
        }
        ScreenAction::None
    }

    /// `Open("chat_send")` requests coordinator call `send` with current session.
    pub fn key(&mut self, key: &str, history: &mut ChatHistory) -> ScreenAction {
        match key {
            "key.keyboard.escape" => return ScreenAction::Back,
            "key.keyboard.space" => return ScreenAction::None,
            "key.keyboard.backspace" => {
                self.drafts.entry(self.selected).or_default().pop();
                self.refresh(history);
                return ScreenAction::None;
            }
            _ => {}
        }
        match self.list.key(key) {
            Some(a) => self.activate(a, history),
            None => ScreenAction::None,
        }
    }
    pub fn ch(&mut self, c: char, history: &ChatHistory) {
        if !c.is_control() && self.draft().encode_utf16().count() + c.len_utf16() <= 256 {
            self.drafts.entry(self.selected).or_default().push(c);
            self.refresh(history);
        }
    }
    pub fn click(
        &mut self,
        mouse: [f32; 2],
        size: [f32; 2],
        history: &mut ChatHistory,
    ) -> ScreenAction {
        let panel = list_panel(size, &self.list, 440.0);
        match self.list.click(mouse, panel) {
            Some(a) => self.activate(a, history),
            None => ScreenAction::None,
        }
    }
    pub fn scroll(&mut self, delta: f64) {
        self.list.scroll(delta);
    }
    pub fn tick(&mut self) {}
    pub fn draw(
        &self,
        d: &mut dyn mod_api::DrawContext,
        size: [f32; 2],
        mouse: [f32; 2],
        _now_ms: u64,
    ) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        let panel = list_panel(size, &self.list, 440.0);
        draw_panel(d, panel);
        title(d, panel, "Chat");
        self.list.draw(d, panel, mouse);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chat::{ChatKeys, RouteCtx, SessionInfo};

    #[test]
    fn drafts_and_reconnect_confirmation_fail_closed() {
        let keys = ChatKeys::generate().unwrap();
        let session = SessionInfo {
            id: 1,
            server: "test".into(),
        };
        let online = vec![(2, "Alice".into()), (3, "Bob".into())];
        let ctx = RouteCtx {
            local_uuid: 1,
            local_name: "Me",
            private_key: keys.private(),
            online: &online,
            session: &session,
            now_ms: 0,
        };
        let mut history = ChatHistory::new();
        history.open("Alice", &ctx).unwrap();
        history.open("Bob", &ctx).unwrap();
        let mut s = ChatScreen::new(&history);
        s.ch('p', &history);
        s.select(&mut history, Some(2));
        s.ch('a', &history);
        s.select(&mut history, Some(3));
        s.ch('b', &history);
        s.select(&mut history, Some(2));
        assert_eq!(s.draft(), "a");
        history.disconnect();
        history.open("Alice", &ctx).unwrap();
        let recipient = Recipient {
            uuid: 2,
            name: "Alice".into(),
            key: None,
        };
        s.send(&history, true, 1, Some(&recipient), keys.public());
        assert!(s.pending_send.is_none());
        assert_eq!(s.confirming, Some(2));
        assert_eq!(s.list.sel, 0);
        s.activate(s.conversations.len() + 3, &mut history);
        assert!(!history.requires_plaintext_confirmation(2));
        s.send(&history, true, 1, Some(&recipient), keys.public());
        let intent = s.pending_send.take().unwrap();
        assert_eq!(intent.payload, "msg Alice a");
        s.sent(&intent, &history);
        assert_eq!(s.draft(), "");
        s.select(&mut history, None);
        assert_eq!(s.draft(), "p");
        history.cycle_encryption(2);
        s.select(&mut history, Some(2));
        s.ch('x', &history);
        s.send(&history, true, 1, Some(&recipient), keys.public());
        assert!(s.pending_send.is_none());
        assert_eq!(s.draft(), "x");
    }
}
