//! Chat screen. Coordinator owns history, connection state and host writes.
//! Call `refresh` after history changes; prepare and drain sends in the coordinator.
//! Send only after rechecking connection, recipient and encryption mode. On host
//! success call `sent`; on failure leave the draft intact. Clear this screen on
//! disconnect/account or server change so drafts never cross security scopes.
//! `app::route_ctx` must supply Unix-epoch milliseconds, not `host.millis()`.

use std::cell::RefCell;
use std::collections::BTreeMap;

#[path = "../chat_fonts.rs"]
mod chat_fonts;
use chat_fonts::ChatFont;

use super::{
    List, Row, ScreenAction, button, button_row, color, draw_panel, emoji::EmojiScreen, fit,
    in_rect, list_panel, panel_rect, screen_bg, shadow, title,
};
use crate::chat::{self, ChatHistory, ChatMode, Recipient};
use crate::themes::ThemeColor as C;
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

#[derive(PartialEq)]
struct Request {
    id: Option<u128>,
    name: Option<String>,
    mode: Option<ChatMode>,
    draft: String,
}

enum Picker {
    Fonts {
        list: RefCell<List>,
        width: std::cell::Cell<f32>,
    },
    Chats {
        list: RefCell<List>,
        query: String,
        ids: Vec<u128>,
    },
    Emoji(RefCell<EmojiScreen>),
}

#[derive(Default)]
struct Transcript {
    revision: Option<u64>,
    day: u64,
    rows: Vec<(String, bool)>,
    lines: Vec<(String, bool)>,
    width: f32,
    start: usize,
    max_start: usize,
}

pub struct ChatScreen {
    selected: Option<u128>,
    drafts: BTreeMap<Option<u128>, String>,
    list: List,
    recipient: String,
    transcript: RefCell<Transcript>,
    requested: Option<Request>,
    confirming: Option<Request>,
    font: ChatFont,
    picker: Option<Picker>,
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
            recipient: String::new(),
            transcript: RefCell::default(),
            requested: None,
            confirming: None,
            font: ChatFont::Normal,
            picker: None,
            pending_send: None,
            error: None,
        };
        screen.refresh(history);
        screen.focus_input();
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
        self.picker = None;
        self.transcript.get_mut().reset();
        history.remember_chat(id);
        self.confirming = None;
        self.error = None;
        self.refresh(history);
        self.focus_input();
    }

    fn focus_input(&mut self) {
        self.list.sel = self.list.actions() - 1;
    }

    fn request(&self, history: &ChatHistory) -> Request {
        Request {
            id: self.selected,
            name: self
                .selected
                .and_then(|id| history.conversation(id))
                .map(|c| c.name.clone()),
            mode: self.selected.and_then(|id| history.encryption_mode(id)),
            draft: self.draft().to_owned(),
        }
    }

    pub fn refresh(&mut self, history: &ChatHistory) {
        if self
            .selected
            .is_some_and(|id| history.conversation(id).is_none())
        {
            self.selected = None;
            self.confirming = None;
            self.picker = None;
            self.error = None;
            self.transcript.get_mut().reset();
        }
        self.recipient = self
            .selected
            .and_then(|id| history.conversation(id))
            .map_or_else(|| "Public".into(), |c| c.name.clone());
        self.transcript.get_mut().refresh(
            history,
            self.selected,
            crate::utilities::now_millis() as u64,
        );
        if let Some(Picker::Chats { list, query, ids }) = &mut self.picker {
            let list = list.get_mut();
            let selected = ids.get(list.sel).copied();
            let needle = query.trim().to_ascii_lowercase();
            let mut matches: Vec<_> = history
                .conversations()
                .iter()
                .filter(|c| c.name.to_ascii_lowercase().contains(&needle))
                .collect();
            matches.sort_by_cached_key(|c| c.name.to_ascii_lowercase());
            *ids = matches.iter().map(|c| c.id).collect();
            let mut rows: Vec<_> = matches
                .iter()
                .map(|c| {
                    Row::Buttons(vec![format!(
                        "{}{}",
                        if Some(c.id) == self.selected {
                            "✓ "
                        } else {
                            ""
                        },
                        c.name
                    )])
                })
                .collect();
            if rows.is_empty() {
                rows.push(Row::Label("No matching players".into()));
            }
            rows.push(Row::Buttons(vec!["Back".into()]));
            list.set_rows(rows);
            if let Some(id) = selected {
                list.sel = ids.iter().position(|&i| i == id).unwrap_or(ids.len());
            }
        }
        let mut options = vec![format!("Font: {}", self.font.label())];
        if let Some(id) = self.selected {
            options.push(
                match history.encryption_mode(id) {
                    None => "Plaintext",
                    Some(ChatMode::Cc) => "CC encrypted",
                    Some(ChatMode::Spotlight) => "Spotlight encrypted",
                }
                .into(),
            );
        }
        let mut rows = vec![
            Row::Buttons(vec!["Public".into(), "Chats".into(), "Back".into()]),
            Row::Buttons(options),
        ];
        if self.confirming.is_some() {
            rows.push(Row::Buttons(vec![
                "Confirm plaintext".into(),
                "Cancel".into(),
            ]));
        }
        rows.push(Row::Buttons(vec!["☺".into(), "Send".into()]));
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
        // The coordinator defers host writes to the next tick. Never retarget that click.
        if let Some(request) = self.requested.take() {
            if request != self.request(history)
                || request.name.as_deref() != recipient.map(|r| r.name.as_str())
            {
                self.error = Some("Conversation changed; review before sending".into());
                return;
            }
        }
        let text = self.draft().trim().to_owned();
        if text.is_empty() {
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
                    self.confirming = Some(self.request(history));
                    // Never let a second Enter confirm an unexpected plaintext downgrade.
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
            .is_some_and(|draft| draft.trim() == intent.text)
        {
            self.drafts.remove(&intent.conversation);
        }
        if self.selected == intent.conversation {
            self.transcript.get_mut().follow_latest();
        }
        self.refresh(history);
    }

    fn activate(&mut self, action: usize, history: &mut ChatHistory) -> ScreenAction {
        match self.list.action_pos(action) {
            Some((0, 0)) => self.select(history, None),
            Some((0, 1)) => {
                self.picker = Some(Picker::Chats {
                    list: RefCell::new(List::new(vec![])),
                    query: String::new(),
                    ids: vec![],
                });
                self.refresh(history);
            }
            Some((0, 2)) => return ScreenAction::Back,
            Some((1, 0)) => {
                let mut list = List::new(font_rows(self.font, 360.0, |s| {
                    s.chars().count() as f32 * 6.0
                }));
                list.sel = self.font as usize;
                self.picker = Some(Picker::Fonts {
                    list: RefCell::new(list),
                    width: Default::default(),
                });
            }
            Some((1, 1)) => {
                if let Some(id) = self.selected {
                    history.cycle_encryption(id);
                }
                self.edited(history);
            }
            Some((2, col)) if self.confirming.is_some() => {
                let expected = self.confirming.take();
                self.edited(history);
                if col == 0 {
                    if let Some(id) = self
                        .selected
                        .filter(|&id| history.requires_plaintext_confirmation(id))
                    {
                        if expected == Some(self.request(history))
                            && history.encryption_mode(id).is_none()
                        {
                            history.confirm_plaintext(id);
                            return self.request_send(history);
                        }
                    }
                    self.error = Some("Conversation changed; review before sending".into());
                }
            }
            Some((_, 0)) => self.picker = Some(Picker::Emoji(RefCell::new(EmojiScreen::new(true)))),
            Some((_, 1)) => return self.request_send(history),
            _ => {}
        }
        ScreenAction::None
    }

    fn request_send(&mut self, history: &ChatHistory) -> ScreenAction {
        if self.draft().trim().is_empty() {
            return ScreenAction::None;
        }
        self.requested = Some(self.request(history));
        ScreenAction::Open("chat_send")
    }

    fn edited(&mut self, history: &ChatHistory) {
        self.confirming = None;
        self.error = None;
        self.refresh(history);
        self.focus_input();
    }

    fn close_picker(&mut self, action: Option<usize>, history: &mut ChatHistory) {
        match self.picker.take() {
            Some(Picker::Fonts { .. }) => {
                if let Some(&font) = action.and_then(|i| ChatFont::ALL.get(i)) {
                    self.font = font;
                }
            }
            Some(Picker::Chats { ids, .. }) => {
                if let Some(&id) = action.and_then(|i| ids.get(i)) {
                    self.select(history, Some(id));
                }
            }
            Some(Picker::Emoji(emoji)) => {
                if let Some(text) = emoji.into_inner().pending_selection {
                    self.insert(&text, history);
                }
            }
            None => {}
        }
        self.refresh(history);
        self.focus_input();
    }

    /// `Open("chat_send")` requests coordinator call `send` with current session.
    pub fn key(&mut self, key: &str, history: &mut ChatHistory) -> ScreenAction {
        if let Some(picker) = &mut self.picker {
            if key == "key.keyboard.escape" {
                self.close_picker(None, history);
                return ScreenAction::None;
            }
            let action = match picker {
                Picker::Emoji(emoji) => {
                    (emoji.get_mut().key(key, 0) == ScreenAction::Back).then_some(0)
                }
                Picker::Fonts { list, .. } => list.get_mut().key(key),
                Picker::Chats { list, query, ids } => match key {
                    "key.keyboard.backspace" => {
                        query.pop();
                        ids.clear();
                        list.get_mut().sel = 0;
                        self.refresh(history);
                        None
                    }
                    "key.keyboard.space" => None,
                    _ => list.get_mut().key(key),
                },
            };
            if action.is_some() {
                self.close_picker(action, history);
            }
            return ScreenAction::None;
        }
        match key {
            "key.keyboard.escape" => return ScreenAction::Back,
            "key.keyboard.space" => return ScreenAction::None,
            "key.keyboard.backspace" => {
                if let Some(draft) = self.drafts.get_mut(&self.selected) {
                    draft.pop();
                }
                self.edited(history);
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
        if c.is_control() || c == '§' {
            return;
        }
        match &mut self.picker {
            Some(Picker::Fonts { .. }) => {}
            Some(Picker::Emoji(emoji)) => emoji.get_mut().ch(c),
            Some(Picker::Chats { list, query, ids }) => {
                if query.encode_utf16().count() + c.len_utf16() <= 16 {
                    query.push(c);
                    list.get_mut().sel = 0;
                    ids.clear();
                    self.refresh(history);
                }
            }
            None => self.insert(&self.font.convert(c.encode_utf8(&mut [0; 4])), history),
        }
    }

    fn insert(&mut self, text: &str, history: &ChatHistory) {
        if self.draft().encode_utf16().count() + text.encode_utf16().count() <= 256 {
            self.drafts.entry(self.selected).or_default().push_str(text);
            self.edited(history);
        }
    }
    pub fn click(
        &mut self,
        mouse: [f32; 2],
        size: [f32; 2],
        history: &mut ChatHistory,
    ) -> ScreenAction {
        if let Some(picker) = &mut self.picker {
            let action = match picker {
                Picker::Emoji(emoji) => {
                    (emoji.get_mut().click(mouse, size) == ScreenAction::Back).then_some(0)
                }
                Picker::Fonts { list, .. } | Picker::Chats { list, .. } => {
                    let list = list.get_mut();
                    let panel = picker_panel(size, list);
                    list.click(mouse, panel)
                }
            };
            if action.is_some() {
                self.close_picker(action, history);
            }
            return ScreenAction::None;
        }
        let panel = panel_rect(size, 640.0, 400.0);
        if in_rect(mouse, input_rect(panel)) {
            self.focus_input();
        }
        for i in 0..self.list.actions() {
            if in_rect(mouse, self.control(panel, i)) {
                self.list.sel = i;
                return self.activate(i, history);
            }
        }
        ScreenAction::None
    }
    pub fn scroll(&mut self, delta: f64) {
        match &mut self.picker {
            Some(Picker::Emoji(emoji)) => emoji.get_mut().scroll(delta),
            Some(Picker::Fonts { list, .. } | Picker::Chats { list, .. }) => {
                list.get_mut().scroll(delta)
            }
            None => {
                let t = self.transcript.get_mut();
                t.start = t
                    .start
                    .saturating_add_signed((-delta * 2.0) as isize)
                    .min(t.max_start);
            }
        }
    }
    pub fn tick(&mut self) {}

    fn control(&self, [x, y, w, h]: [f32; 4], index: usize) -> [f32; 4] {
        let (row, col) = self.list.action_pos(index).unwrap();
        if row == self.list.rows.len() - 1 {
            let width = if col == 0 { 24.0 } else { 46.0 };
            return [
                x + w - if col == 0 { 80.0 } else { 54.0 },
                y + h - 28.0,
                width,
                20.0,
            ];
        }
        button_row(
            [
                x + 8.0,
                y + 22.0 + 23.0 * row as f32,
                (w - 16.0).max(0.0),
                20.0,
            ],
            self.list.rows[row].actions(),
            col,
        )
    }

    pub fn draw(
        &self,
        d: &mut dyn mod_api::DrawContext,
        size: [f32; 2],
        mouse: [f32; 2],
        now_ms: u64,
    ) {
        if let Some(Picker::Emoji(emoji)) = &self.picker {
            return emoji.borrow_mut().draw(d, size, mouse, now_ms);
        }
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        if let Some(Picker::Fonts { list, width }) = &self.picker {
            let mut list = list.borrow_mut();
            let available = (size[0] - 40.0).clamp(1.0, 360.0);
            if width.replace(available) != available {
                list.set_rows(font_rows(self.font, available, |s| d.text_width(s)));
            }
            let panel = picker_panel(size, &mut list);
            draw_panel(d, panel);
            title(d, panel, "Choose Unicode font");
            list.draw(d, panel, mouse);
            return;
        }
        if let Some(Picker::Chats { list, query, .. }) = &self.picker {
            let mut list = list.borrow_mut();
            let panel = picker_panel(size, &mut list);
            draw_panel(d, panel);
            let label = fit(d, &format!("Search players: {query}_"), panel[2] - 12.0);
            title(d, panel, &label);
            list.draw(d, panel, mouse);
            return;
        }
        let panel @ [x, y, w, h] = panel_rect(size, 640.0, 400.0);
        draw_panel(d, panel);
        title(d, panel, &self.recipient);
        let mut action = 0;
        for row in &self.list.rows {
            if let Row::Buttons(labels) = row {
                for label in labels {
                    button(
                        d,
                        self.control(panel, action),
                        label,
                        mouse,
                        self.list.sel == action,
                        true,
                    );
                    action += 1;
                }
            }
        }
        let input = input_rect(panel);
        super::locations::input(d, input, self.draft(), self.list.sel + 1 == action, now_ms);
        if self.draft().is_empty() {
            let hint = fit(d, &format!("Message {}", self.recipient), input[2] - 14.0);
            d.text(
                &hint,
                [input[0] + 7.0, input[1] + 6.0],
                color(C::TextMuted),
                shadow(),
            );
        }
        let top = y
            + if self.confirming.is_some() {
                let warning = fit(
                    d,
                    "Plaintext is visible to the server. Confirm only after reviewing this conversation.",
                    w - 16.0,
                );
                d.text(
                    &warning,
                    [x + 8.0, y + 92.0],
                    super::error_color(),
                    shadow(),
                );
                108.0
            } else {
                71.0
            };
        let mut bottom = y + h - 32.0;
        if let Some(error) = &self.error {
            bottom -= super::TEXT_H;
            let text = fit(d, error, w - 16.0);
            d.text(&text, [x + 8.0, bottom], super::error_color(), shadow());
        }
        self.transcript
            .borrow_mut()
            .draw(d, [x + 8.0, top, w - 16.0, bottom - top]);
    }
}

fn input_rect([x, y, w, h]: [f32; 4]) -> [f32; 4] {
    [x + 8.0, y + h - 28.0, (w - 92.0).max(1.0), 20.0]
}

// Keep the selection and its preview together, including after a resize.
fn picker_panel(size: [f32; 2], list: &mut List) -> [f32; 4] {
    let panel = list_panel(size, list, 440.0);
    if let Some((row, _)) = list.action_pos(list.sel) {
        let end = list
            .action_pos(list.sel + 1)
            .map_or(list.rows.len(), |(r, _)| r);
        let mut budget = panel[3] - super::CONTENT_PAD - super::CONTENT_TOP;
        let mut start = end;
        while start > 0 && list.rows[start - 1].height() <= budget {
            start -= 1;
            budget -= list.rows[start].height();
        }
        list.scroll = list.scroll.clamp(start.min(row), row);
    }
    panel
}

impl Transcript {
    fn reset(&mut self) {
        self.revision = None;
        self.follow_latest();
    }

    fn follow_latest(&mut self) {
        self.start = self.max_start;
    }

    fn refresh(&mut self, history: &ChatHistory, id: Option<u128>, now: u64) {
        let today = local_ms(now);
        let day = today / 86_400_000;
        if self.revision == Some(history.revision) && self.day == day {
            return;
        }
        self.revision = Some(history.revision);
        self.day = day;
        self.width = 0.0;
        self.rows.clear();
        let mut previous = None;
        for m in history.messages(id) {
            if chat::chat_timestamp_needed(previous, m.timestamp_ms) {
                self.rows.push((
                    chat::format_chat_time(local_ms(m.timestamp_ms), today),
                    true,
                ));
            }
            previous = Some(m.timestamp_ms);
            if let Some((_, name)) = &m.sender {
                let prefix = if m.encrypted { "[encrypted] " } else { "" };
                self.rows
                    .push((format!("{prefix}{name}: {}", m.text), false));
            } else {
                self.rows.push((m.text.clone(), true));
            }
        }
    }

    fn draw(&mut self, d: &mut dyn mod_api::DrawContext, [x, y, w, h]: [f32; 4]) {
        let count = (h / super::TEXT_H) as usize;
        if count == 0 || w <= 0.0 {
            return;
        }
        if self.width != w {
            self.width = w;
            self.lines.clear();
            for (text, centered) in &self.rows {
                for mut line in text.split('\n') {
                    while !line.is_empty() {
                        let part = fit(d, line, w);
                        let mut end = part.len();
                        if end == 0 {
                            end = line.chars().next().unwrap().len_utf8();
                        } else if end < line.len() && !line[end..].starts_with(' ') {
                            end = part.rfind(' ').filter(|&i| i > 0).unwrap_or(end);
                        }
                        self.lines.push((line[..end].to_owned(), *centered));
                        line = line[end..].trim_start();
                    }
                }
            }
        }
        let max = self.lines.len().saturating_sub(count);
        self.start = if self.start == self.max_start {
            max
        } else {
            self.start.min(max)
        };
        self.max_start = max;
        if d.push_clip([x, y, w, h]).is_err() {
            return;
        }
        for (i, (line, centered)) in self.lines.iter().skip(self.start).take(count).enumerate() {
            let left = if *centered {
                x + (w - d.text_width(line)).max(0.0) / 2.0
            } else {
                x
            };
            d.text(
                line,
                [left, y + i as f32 * super::TEXT_H],
                color(if *centered { C::TextMuted } else { C::Text }),
                shadow(),
            );
        }
        let _ = d.pop_clip();
    }
}

// Use the offset at each instant independently: a group may span a DST change.
fn local_ms(ms: u64) -> u64 {
    #[cfg(unix)]
    if let Ok(seconds) = libc::time_t::try_from(ms / 1000) {
        let mut tm = std::mem::MaybeUninit::uninit();
        // SAFETY: localtime_r initializes the supplied tm on success only.
        if !unsafe { libc::localtime_r(&seconds, tm.as_mut_ptr()) }.is_null() {
            let offset = unsafe { tm.assume_init() }.tm_gmtoff as i64;
            return ms.saturating_add_signed(offset * 1000);
        }
    }
    ms
}

fn font_rows(selected: ChatFont, width: f32, measure: impl Fn(&str) -> f32) -> Vec<Row> {
    let mut rows = Vec::new();
    for font in ChatFont::ALL {
        rows.push(Row::Buttons(vec![format!(
            "{}{}",
            if font == selected { "✓ " } else { "" },
            font.label()
        )]));
        let preview = font.convert(ChatFont::PREVIEW);
        let mut line = String::new();
        for word in preview.split(' ') {
            let next = if line.is_empty() {
                word.to_owned()
            } else {
                format!("{line} {word}")
            };
            if !line.is_empty() && measure(&next) > width {
                rows.push(Row::Label(std::mem::take(&mut line)));
                line = word.to_owned();
            } else {
                line = next;
            }
        }
        if !line.is_empty() {
            rows.push(Row::Label(line));
        }
    }
    rows.push(Row::Buttons(vec!["Back".into()]));
    rows
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chat::{ChatEvent, ChatKeys, RouteCtx, SessionInfo};
    use crate::screens::mock::MockDraw;

    fn action(screen: &ChatScreen, label: &str) -> usize {
        let mut index = 0;
        for row in &screen.list.rows {
            if let Row::Buttons(labels) = row {
                for text in labels {
                    if text.starts_with(label) {
                        return index;
                    }
                    index += 1;
                }
            }
        }
        panic!("Missing control: {label}");
    }

    fn activate(screen: &mut ChatScreen, history: &mut ChatHistory, label: &str) -> ScreenAction {
        screen.activate(action(screen, label), history)
    }

    fn draw(screen: &ChatScreen, size: [f32; 2]) -> MockDraw {
        let mut d = MockDraw::default();
        screen.draw(&mut d, size, [0.0; 2], 0);
        assert_eq!(d.clip_depth, 0);
        d
    }

    #[test]
    fn formatted_input_chooser_and_limits() {
        let mut history = ChatHistory::new();
        let mut screen = ChatScreen::new(&history);
        assert_eq!(
            screen.key("key.keyboard.enter", &mut history),
            ScreenAction::None
        );
        screen.ch('a', &history);
        activate(&mut screen, &mut history, "Font:");
        screen.ch('x', &history);
        screen.key("key.keyboard.backspace", &mut history);
        assert_eq!(screen.draft(), "a");
        screen.key("key.keyboard.home", &mut history);
        for _ in 0..12 {
            screen.key("key.keyboard.down", &mut history);
        }
        screen.key("key.keyboard.enter", &mut history);
        assert_eq!(screen.font, ChatFont::Bold);
        screen.ch('B', &history);
        assert_eq!(screen.draft(), "a𝐁");
        assert_eq!(
            screen.key("key.keyboard.enter", &mut history),
            ScreenAction::Open("chat_send")
        );
        activate(&mut screen, &mut history, "Font:");
        assert_eq!(
            screen.key("key.keyboard.escape", &mut history),
            ScreenAction::None
        );
        assert_eq!(screen.font, ChatFont::Bold);
        activate(&mut screen, &mut history, "Font:");
        screen.key("key.keyboard.end", &mut history);
        screen.key("key.keyboard.enter", &mut history);
        assert_eq!(screen.font, ChatFont::Bold);
        screen.key("key.keyboard.backspace", &mut history);
        assert_eq!(screen.draft(), "a");
        screen.drafts.insert(None, "a".repeat(255));
        for font in [ChatFont::Bold, ChatFont::Scribble] {
            screen.font = font;
            screen.ch('B', &history);
            assert_eq!(screen.draft().encode_utf16().count(), 255);
        }
        screen.font = ChatFont::Normal;
        screen.ch('B', &history);
        assert_eq!(screen.draft().encode_utf16().count(), 256);
        for c in ['C', '\n', '§'] {
            screen.ch(c, &history);
        }
        assert_eq!(screen.draft().encode_utf16().count(), 256);
    }

    #[test]
    fn previews_wrap_resize_and_mouse_select() {
        for font in ChatFont::ALL {
            let rows = font_rows(font, 100.0, |s| s.chars().count() as f32 * 6.0);
            let first = rows.iter().position(|r| matches!(r, Row::Buttons(labels) if labels[0] == format!("✓ {}", font.label()))).unwrap();
            let preview = rows[first + 1..]
                .iter()
                .take_while(|r| matches!(r, Row::Label(_)))
                .map(|r| match r {
                    Row::Label(s) => s.as_str(),
                    _ => unreachable!(),
                })
                .collect::<Vec<_>>()
                .join(" ");
            assert_eq!(preview, font.convert(ChatFont::PREVIEW));
        }
        let mut history = ChatHistory::new();
        let mut screen = ChatScreen::new(&history);
        screen.font = ChatFont::Bold;
        activate(&mut screen, &mut history, "Font:");
        for size in [[800.0, 600.0], [300.0, 230.0], [210.0, 170.0], [0.0, 0.0]] {
            draw(&screen, size);
        }
        let d = draw(&screen, [300.0, 230.0]);
        assert!(d.texts.iter().any(|(s, _, _)| s == "✓ Bold"));
        // The selected font preview stays with its button after a resize.
        assert!(d.texts.iter().any(|(s, _, _)| s.starts_with("𝐓𝐡𝐞")));
        screen.key("key.keyboard.home", &mut history);
        draw(&screen, [800.0, 600.0]);
        let Some(Picker::Fonts { list, .. }) = &screen.picker else {
            panic!()
        };
        let panel = picker_panel([800.0, 600.0], &mut list.borrow_mut());
        assert_eq!(
            screen.click(
                [panel[0] + 10.0, panel[1] + 30.0],
                [800.0, 600.0],
                &mut history
            ),
            ScreenAction::None
        );
        assert_eq!(screen.font, ChatFont::Normal);
        assert!(screen.picker.is_none());
        for font in ChatFont::ALL {
            screen.font = font;
            activate(&mut screen, &mut history, "Font:");
            let d = draw(&screen, [300.0, 230.0]);
            assert!(
                d.texts
                    .iter()
                    .any(|(s, _, _)| s == &format!("✓ {}", font.label())),
                "{font:?}"
            );
            screen.key("key.keyboard.escape", &mut history);
        }
    }

    #[test]
    fn emoji_picker_inserts_without_font_conversion_and_can_cancel() {
        let mut history = ChatHistory::new();
        let mut screen = ChatScreen::new(&history);
        screen.font = ChatFont::Scribble;
        screen.ch('a', &history);
        activate(&mut screen, &mut history, "☺");
        for c in "fire".chars() {
            screen.ch(c, &history);
        }
        draw(&screen, [640.0, 480.0]);
        screen.key("key.keyboard.enter", &mut history);
        assert_eq!(screen.draft(), "a\u{0338}🔥");
        activate(&mut screen, &mut history, "☺");
        screen.key("key.keyboard.escape", &mut history);
        assert_eq!(screen.draft(), "a\u{0338}🔥");
        screen.drafts.insert(None, "a".repeat(255));
        activate(&mut screen, &mut history, "☺");
        for c in "fire".chars() {
            screen.ch(c, &history);
        }
        screen.key("key.keyboard.enter", &mut history);
        assert_eq!(screen.draft().encode_utf16().count(), 255);
    }

    #[test]
    fn transcript_wraps_scrolls_and_keeps_composer_visible() {
        let history = ChatHistory::new();
        let mut screen = ChatScreen::new(&history);
        screen.ch('x', &history);
        let t = screen.transcript.get_mut();
        t.rows = (0..50)
            .map(|i| (format!("message {i} with a long word 𝐀😀"), false))
            .collect();
        for size in [[640.0, 400.0], [240.0, 200.0]] {
            let d = draw(&screen, size);
            assert!(d.texts.iter().any(|(s, _, _)| s == "Send"));
            assert!(d.texts.iter().any(|(s, _, _)| s == "x"));
            assert!(d.texts.iter().any(|(s, _, _)| s.contains("49")));
        }
        let old = screen.transcript.borrow().start;
        screen.scroll(3.0);
        draw(&screen, [240.0, 200.0]);
        assert!(screen.transcript.borrow().start < old);
        let start = screen.transcript.borrow().start;
        screen.ch('y', &history);
        assert_eq!(screen.transcript.borrow().start, start);
        draw(&screen, [0.0, 0.0]);
    }

    #[test]
    fn switching_drafts_grouping_and_deferred_send_safety() {
        let keys = ChatKeys::generate().unwrap();
        let session = SessionInfo {
            id: 1,
            server: "test".into(),
        };
        let online = [(2, "Alice".into()), (3, "Bob".into())];
        let mut ctx = RouteCtx {
            local_uuid: 1,
            local_name: "Me",
            private_key: keys.private(),
            online: &online,
            session: &session,
            now_ms: 1_700_000_000_000,
        };
        let mut history = ChatHistory::new();
        history.open("Alice", &ctx).unwrap();
        history.open("Bob", &ctx).unwrap();
        let base = ctx.now_ms;
        for delta in [0, 299_999, 599_999, 599_998] {
            ctx.now_ms = base + delta;
            history.route(
                ChatEvent::DmIncoming {
                    sender: 2,
                    sender_name: "Alice",
                    text: "hello",
                },
                &ctx,
            );
        }
        let mut screen = ChatScreen::new(&history);
        screen.ch('p', &history);
        activate(&mut screen, &mut history, "Chats");
        for c in "ali".chars() {
            screen.ch(c, &history);
        }
        screen.key("key.keyboard.enter", &mut history);
        assert_eq!(screen.selected(), Some(2));
        assert_eq!(history.last_chat(), Some(2));
        activate(&mut screen, &mut history, "Chats");
        for c in "nobody".chars() {
            screen.ch(c, &history);
        }
        let d = draw(&screen, [800.0, 600.0]);
        assert!(d.texts.iter().any(|(s, _, _)| s == "No matching players"));
        screen.key("key.keyboard.enter", &mut history);
        assert_eq!(screen.selected(), Some(2));
        screen.font = ChatFont::Bold;
        screen.ch('A', &history);
        let rows = &screen.transcript.borrow().rows.clone();
        assert_eq!(rows.iter().filter(|(_, centered)| *centered).count(), 2);
        let now = crate::utilities::now_millis() as u64;
        assert_eq!(
            rows[0].0,
            chat::format_chat_time(local_ms(base), local_ms(now))
        );
        assert_eq!(
            rows[3].0,
            chat::format_chat_time(local_ms(base + 599_999), local_ms(now))
        );
        let mut transcript = Transcript::default();
        transcript.refresh(&history, Some(2), base);
        assert_eq!(
            transcript.rows[0].0,
            chat::format_chat_time(local_ms(base), local_ms(base))
        );
        transcript.refresh(&history, Some(2), base + 2 * 86_400_000);
        assert_eq!(
            transcript.rows[0].0,
            chat::format_chat_time(local_ms(base), local_ms(base + 2 * 86_400_000))
        );
        screen.select(&mut history, Some(3));
        screen.ch('B', &history);
        assert!(screen.transcript.borrow().rows.is_empty());
        screen.select(&mut history, Some(2));
        assert_eq!(screen.draft(), "𝐀");
        assert_eq!(screen.transcript.borrow().rows, *rows);
        screen.select(&mut history, Some(999));
        assert_eq!(screen.selected(), Some(2));
        assert_eq!(
            screen.key("key.keyboard.enter", &mut history),
            ScreenAction::Open("chat_send")
        );
        screen.select(&mut history, Some(3));
        let bob = Recipient {
            uuid: 3,
            name: "Bob".into(),
            key: None,
        };
        screen.send(&history, true, 1, Some(&bob), keys.public());
        assert!(screen.pending_send.is_none());
        assert!(
            screen
                .error
                .as_deref()
                .unwrap()
                .contains("Conversation changed")
        );
        assert_eq!(screen.draft(), "𝐁");
        screen.select(&mut history, Some(2));
        let alice = Recipient {
            uuid: 2,
            name: "Alice".into(),
            key: None,
        };
        screen.key("key.keyboard.enter", &mut history);
        history.cycle_encryption(2);
        screen.send(&history, true, 1, Some(&alice), keys.public());
        assert!(screen.pending_send.is_none());
        history.cycle_encryption(2);
        history.cycle_encryption(2);
        screen.key("key.keyboard.enter", &mut history);
        screen.ch('C', &history);
        screen.send(&history, true, 1, Some(&alice), keys.public());
        assert!(screen.pending_send.is_none());
        screen.key("key.keyboard.enter", &mut history);
        screen.send(&history, true, 1, Some(&alice), keys.public());
        let intent = screen.pending_send.take().unwrap();
        assert_eq!(intent.text, "𝐀𝐂");
        assert_eq!(intent.payload, "msg Alice 𝐀𝐂");
        screen.select(&mut history, Some(3));
        screen.sent(&intent, &history);
        assert_eq!(screen.draft(), "𝐁");
        screen.select(&mut history, Some(2));
        assert_eq!(screen.draft(), "");
        screen.select(&mut history, None);
        assert_eq!(screen.draft(), "p");
        screen.drafts.insert(None, "  public  ".into());
        screen.key("key.keyboard.enter", &mut history);
        screen.send(&history, true, 1, None, keys.public());
        let intent = screen.pending_send.take().unwrap();
        assert_eq!(intent.payload, "public");
        screen.sent(&intent, &history);
        assert_eq!(screen.draft(), "");
        screen.select(&mut history, Some(2));
        screen.ch('D', &history);
        history.disconnect();
        screen.refresh(&history);
        assert_eq!(screen.selected(), None);
        assert!(screen.transcript.borrow().rows.is_empty());
        history.open("Alice", &ctx).unwrap();
        screen.select(&mut history, Some(2));
        screen.send(&history, true, 1, Some(&alice), keys.public());
        assert!(screen.confirming.is_some());
        screen.ch('E', &history);
        assert!(screen.confirming.is_none());
        screen.send(&history, true, 1, Some(&alice), keys.public());
        assert!(screen.confirming.is_some());
        assert_eq!(
            activate(&mut screen, &mut history, "Confirm plaintext"),
            ScreenAction::Open("chat_send")
        );
        screen.send(&history, true, 1, Some(&alice), keys.public());
        let intent = screen.pending_send.take().unwrap();
        assert_eq!(intent.text, "𝐃𝐄");
        assert!(!history.requires_plaintext_confirmation(2));
        screen.ch('F', &history);
        screen.sent(&intent, &history);
        assert_eq!(screen.draft(), "𝐃𝐄𝐅");
    }
}
