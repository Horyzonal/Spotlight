use super::{button, draw_panel, in_rect, panel_rect, screen_bg, title, ScreenAction, MUTED, TEXT, ACCENT};

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlayerRow { pub id: u128, pub name: String, pub latency: i32 }

pub struct PlayersScreen {
    pub ping: bool,
    pub list: bool,
    pub rows: Vec<PlayerRow>,
    query: String,
    selected: usize,
    offset: usize,
    pub pending_clipboard: Option<String>,
    pub notice: Option<String>,
    pub latency: Option<u32>,
    ticks: u32,
    trips: u32,
    last_latency: Option<u32>,
}
impl PlayersScreen {
    pub fn new(ping: bool, rows: Vec<PlayerRow>, latency: Option<u32>) -> Self {
        Self { ping, list: false, rows, query: String::new(), selected: 0, offset: 0, pending_clipboard: None, notice: None, latency, ticks: 0, trips: 0, last_latency: None }
    }
    fn results(&self) -> Vec<usize> {
        let mut indices: Vec<usize> = (0..self.rows.len()).collect();
        if self.ping { indices.sort_by_key(|&i| (self.rows[i].name.to_lowercase(), self.rows[i].name.clone(), self.rows[i].id)); }
        let strings: Vec<_> = indices.iter().map(|&i| (crate::world::uuid_string(self.rows[i].id), self.rows[i].name.clone())).collect();
        let fields: Vec<_> = strings.iter().map(|(id, name)| (id.as_str(), [name.as_str(), "minecraft:player", id.as_str()])).collect();
        let refs: Vec<_> = fields.iter().map(|(id, fields)| (*id, fields.as_slice())).collect();
        crate::fuzzy::rank_fields(&self.query, &refs, &[], &[], refs.len()).into_iter().map(|(i, _)| indices[i]).collect()
    }
    pub fn refresh(&mut self, rows: Vec<PlayerRow>, latency: Option<u32>) {
        let selected_id = self.results().get(self.selected).map(|&i| self.rows[i].id);
        self.rows = rows;
        self.latency = latency;
        let results = self.results();
        self.selected = selected_id.and_then(|id| results.iter().position(|&i| self.rows[i].id == id)).unwrap_or(self.selected).min(results.len().saturating_sub(1));
        self.offset = self.offset.min(self.selected);
    }
    fn activate(&mut self) -> ScreenAction {
        if self.ping && !self.list { self.list = true; return ScreenAction::None; }
        if self.ping { self.notice = Some("Copying player latency is unavailable from host".into()); return ScreenAction::None; }
        if let Some(&i) = self.results().get(self.selected) { self.pending_clipboard = Some(crate::world::uuid_string(self.rows[i].id)); }
        ScreenAction::None
    }
    pub fn key(&mut self, key: &str, modifiers: u32) -> ScreenAction {
        match key {
            "key.keyboard.escape" => { if self.ping && self.list { self.list = false; return ScreenAction::None; } return ScreenAction::Back; }
            "key.keyboard.enter" | "key.keyboard.keypad.enter" if modifiers & 4 == 0 => return self.activate(),
            "key.keyboard.backspace" if !self.ping || self.list => { self.query.pop(); self.selected = 0; self.offset = 0; }
            "key.keyboard.up" if (!self.ping || self.list) && modifiers & (2 | 4 | 8) == 0 => self.selected = self.selected.saturating_sub(1),
            "key.keyboard.down" if (!self.ping || self.list) && modifiers & (2 | 4 | 8) == 0 => self.selected = (self.selected + 1).min(self.results().len().saturating_sub(1)),
            "key.keyboard.tab" if (!self.ping || self.list) && modifiers & (2 | 4 | 8) == 0 && !self.results().is_empty() => { let n = self.results().len(); self.selected = if modifiers & 1 != 0 { (self.selected + n - 1) % n } else { (self.selected + 1) % n }; }
            _ => {}
        }
        self.offset = self.offset.min(self.selected);
        ScreenAction::None
    }
    pub fn ch(&mut self, c: char) { if (!self.ping || self.list) && !c.is_control() && self.query.encode_utf16().count() + c.len_utf16() <= 32768 { self.query.push(c); self.selected = 0; self.offset = 0; self.notice = None; } }
    pub fn scroll(&mut self, delta: f64) { if delta != 0.0 { self.key(if delta > 0.0 { "key.keyboard.up" } else { "key.keyboard.down" }, 0); } }
    pub fn tick(&mut self) {
        self.ticks = self.ticks.wrapping_add(1);
        if let Some(ms) = self.latency.filter(|&ms| ms > 0) {
            let cycle = ((u64::from(ms) * 20 + 999) / 1000).max(2) as u32;
            if self.ticks % cycle == 0 { self.trips = self.trips.saturating_add(1); self.last_latency = Some(ms); }
        }
    }
    pub fn click(&mut self, mouse: [f32; 2], size: [f32; 2]) -> ScreenAction {
        if self.ping && !self.list {
            let p = panel_rect(size, 560.0, 250.0);
            let row = [p[0]+16.0, p[1]+p[3]-38.0, (p[2]-32.0).max(1.0), 20.0];
            if in_rect(mouse, super::button_row(row, 2, 0)) { return ScreenAction::Back; }
            if in_rect(mouse, super::button_row(row, 2, 1)) { self.list = true; }
            return ScreenAction::None;
        }
        let width = (size[0]-16.0).max(1.0).min(520.0); let left = (size[0]-width)/2.0;
        let row_step = if self.ping { 24.0 } else { 38.0 };
        let top = if self.ping { 52.0 } else { 38.0 };
        let count = ((size[1] - if self.ping {114.0} else {100.0}) / row_step).floor().clamp(0.0, if self.ping {10000.0} else {12.0}) as usize;
        let offset = self.offset.min(self.selected).max((self.selected+1).saturating_sub(count.max(1)));
        if in_rect(mouse, [left, (size[1]-48.0).max(34.0), if self.ping {(width-4.0)/2.0} else {width}, 20.0]) { return if self.ping { self.list = false; ScreenAction::None } else { ScreenAction::Back }; }
        if self.ping && in_rect(mouse, [left+(width-4.0)/2.0+4.0, (size[1]-48.0).max(34.0), (width-4.0)/2.0, 20.0]) { self.list = false; return ScreenAction::None; }
        for row in 0..count.min(self.results().len().saturating_sub(offset)) {
            if in_rect(mouse, [left, top+row as f32*row_step, width, 20.0]) { self.selected = offset+row; self.offset = offset; return self.activate(); }
        }
        ScreenAction::None
    }
    pub fn draw(&self, d: &mut dyn mod_api::DrawContext, size: [f32; 2], mouse: [f32; 2], now: u64) {
        d.fill([0.0, 0.0, size[0], size[1]], screen_bg());
        if self.ping && !self.list {
            let p = panel_rect(size, 560.0, 250.0); draw_panel(d, p); title(d, p, "VISUAL PING");
            let text = self.latency.map(|n| format!("{n} ms")).unwrap_or_else(|| "Detecting…".into());
            d.text(&text, [p[0]+p[2]/2.0-d.text_width(&text)/2.0, p[1]+38.0], TEXT, false);
            let start = p[0]+90.0; let end = p[0]+p[2]-90.0; let y = p[1]+112.0;
            d.fill([start, y, (end-start).max(0.0), 1.0], MUTED);
            d.text("client", [p[0]+40.0,y+12.0], TEXT, false); d.text("server", [p[0]+p[2]-100.0,y+12.0], TEXT, false);
            if let Some(ms) = self.latency.filter(|&ms| ms > 0) {
                let cycle = ((u64::from(ms)*20+999)/1000).max(2) as u32; let frame = self.ticks % cycle; let outbound = (cycle+1)/2;
                let progress = if frame < outbound { frame as f32 / outbound as f32 } else { (cycle-1-frame) as f32 / (cycle-outbound).max(1) as f32 };
                d.fill([start+(end-start)*progress-6.0,y-6.0,12.0,12.0], ACCENT);
            }
            let status = match self.latency { None => "Waiting for player-list latency".into(), Some(0) => "0 ms · Instant round trip".into(), Some(_) => format!("Round trips: {}{}", self.trips, self.last_latency.map(|n| format!(" · Last: {n} ms")).unwrap_or_default()) };
            d.text(&super::fit(d, &status, p[2]-20.0), [p[0]+10.0,p[1]+162.0], MUTED, false);
            let row = [p[0]+16.0, p[1]+p[3]-38.0, (p[2]-32.0).max(1.0), 20.0];
            for (i,label) in ["Back", "Player list"].iter().enumerate() { button(d, super::button_row(row,2,i), label, mouse, false, true); }
            return;
        }
        let width = (size[0]-16.0).max(1.0).min(520.0); let left = (size[0]-width)/2.0;
        super::locations::input(d, [left,10.0,width,20.0], &self.query, true, now);
        if self.query.is_empty() {
            let hint = if self.ping { "Search player names" } else { "Search names, types or UUIDs" };
            d.text(&super::fit(d, hint, (width - 8.0).max(0.0)), [left + 4.0, 14.0], MUTED, false);
        }
        let results = self.results(); let step = if self.ping {24.0} else {38.0}; let top = if self.ping {52.0} else {38.0};
        let count = ((size[1]-if self.ping {114.0} else {100.0})/step).floor().clamp(0.0, if self.ping {10000.0} else {12.0}) as usize;
        let offset = self.offset.min(self.selected).max((self.selected+1).saturating_sub(count.max(1)));
        if self.ping { d.text(&super::fit(d, &format!("Ping · {}/{} online players · Player / Latency",results.len(),self.rows.len()),width), [left,38.0], MUTED, false); }
        if results.is_empty() { d.text(&super::fit(d, if self.ping {"No matching online players"} else {"No matching online players or loaded entities"},width),[left,top],MUTED,false); }
        if d.push_clip([0.0,top,size[0].max(0.0),(size[1]-top-52.0).max(0.0)]).is_ok() {
            for (row, &i) in results.iter().skip(offset).take(count).enumerate() {
                let r = &self.rows[i]; let y = top+row as f32*step;
                let text = if self.ping { format!("{} · {}",r.name,if r.latency < 0 {"Unknown".into()} else {format!("{} ms",r.latency)}) } else { format!("{} · minecraft:player",r.name) };
                button(d,[left,y,width,20.0],&text,mouse,offset+row==self.selected,true);
                if !self.ping { d.text(&super::fit(d,&crate::world::uuid_string(r.id),width),[left,y+22.0],MUTED,false); }
            }
            let _ = d.pop_clip();
        }
        if let Some(notice) = &self.notice { d.text(&super::fit(d,notice,width),[left,(size[1]-62.0).max(0.0)],MUTED,false); }
        let y = (size[1]-48.0).max(34.0);
        if self.ping { let half=(width-4.0)/2.0; button(d,[left,y,half,20.0],"Back",mouse,false,true); button(d,[left+half+4.0,y,half,20.0],"Visual ping",mouse,false,true); }
        else { button(d,[left,y,width,20.0],"Back",mouse,false,true); }
    }

}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn modified_navigation_and_confirmation_are_ignored() {
        let rows = vec![PlayerRow { id: 1, name: "Alex".into(), latency: 10 }, PlayerRow { id: 2, name: "Steve".into(), latency: 20 }];
        let mut s = PlayersScreen::new(false, rows, None);
        for modifier in [2, 4, 8] {
            s.key("key.keyboard.down", modifier);
            s.key("key.keyboard.tab", modifier);
            assert_eq!(s.selected, 0);
        }
        s.key("key.keyboard.enter", 4);
        assert!(s.pending_clipboard.is_none());
        s.key("key.keyboard.down", 0);
        assert_eq!(s.selected, 1);
    }

    #[test]
    fn search_refresh_and_copy() {
        let row = |id, name: &str| PlayerRow { id, name: name.into(), latency: -1 };
        let mut s = PlayersScreen::new(false, vec![row(1, "Alex"), row(2, "Steve")], None);
        for c in "ste".chars() { s.ch(c); }
        s.key("key.keyboard.enter", 0);
        assert_eq!(s.pending_clipboard.take().as_deref(), Some("00000000-0000-0000-0000-000000000002"));
        s.refresh(vec![row(1, "Alex")], None);
        s.key("key.keyboard.enter", 0);
        assert!(s.pending_clipboard.is_none());
    }
}
