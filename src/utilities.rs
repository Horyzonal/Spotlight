//! Local-only notes. ConfigFiles supplies checked paths and atomic replacement.
//! No raw filesystem access, networking, identity lookup, or hashing.
//! Writes serialize in this process, reload/merge, reject stale record edits.

use std::collections::BTreeMap;
use std::sync::{Mutex, atomic::{AtomicU64, Ordering}};
use std::time::{SystemTime, UNIX_EPOCH};
use mod_api::{ConfigFileError, ConfigFiles, ConfigPath, HostBlockStates};
use crate::storage::{SavedLocation, StorageReader, StorageWriter, StoreError, MAX_BYTES};

pub const MAX_TEXT_LENGTH: usize = 8192;
pub const MAX_NOTES: usize = 4096;
const MAGIC: &str = "spotlight.local-notes.1";
static WRITES: Mutex<()> = Mutex::new(());
static NEXT_ID: AtomicU64 = AtomicU64::new(0);
fn invalid(message: impl Into<String>) -> StoreError { StoreError::Invalid(message.into()) }
fn require(ok: bool, message: &str) -> Result<(), StoreError> { if ok { Ok(()) } else { Err(invalid(message)) } }
fn kotlin_space(c: char) -> bool { (c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c) }

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LocalNoteKind { Death, World, Player }
impl LocalNoteKind {
    fn wire(self) -> &'static str { match self { Self::Death => "DEATH", Self::World => "WORLD", Self::Player => "PLAYER" } }
    fn parse(s: &str) -> Result<Self, StoreError> { match s { "DEATH" => Ok(Self::Death), "WORLD" => Ok(Self::World), "PLAYER" => Ok(Self::Player), _ => Err(invalid("Unknown local note kind")) } }
}
#[derive(Debug, Clone, PartialEq)]
pub struct LocalNote {
    pub id: String,
    pub kind: LocalNoteKind,
    pub text: String,
    /// Milliseconds since Unix epoch.
    pub time: i64,
    pub location: Option<SavedLocation>,
    pub player: Option<String>,
    pub label: String,
}
pub fn now_millis() -> i64 { SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis().min(i64::MAX as u128) as i64).unwrap_or(0) }
/// Time/process/counter identifier, not a random or security token. Collision refused by new-note saves.
pub fn new_note_id() -> String {
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    let counter = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    let value = (nanos << 48) | ((std::process::id() as u128) << 16) | counter as u128;
    uuid_string(value)
}
pub fn uuid_string(value: u128) -> String {
    let s = format!("{value:032x}"); format!("{}-{}-{}-{}-{}", &s[..8], &s[8..12], &s[12..16], &s[16..20], &s[20..])
}
pub fn canonical_uuid(s: &str) -> Result<String, StoreError> {
    let b = s.as_bytes();
    require(b.len() == 36 && b.iter().enumerate().all(|(i, c)| if [8, 13, 18, 23].contains(&i) { *c == b'-' } else { c.is_ascii_hexdigit() }), "Enter a complete UUID; no identity lookup is performed")?;
    Ok(s.to_ascii_lowercase())
}
pub fn valid_dimension(s: &str) -> bool {
    let Some((ns, path)) = s.split_once(':') else { return false; };
    let valid = |s: &str, slash: bool| !s.is_empty() && s.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_.-".contains(&b) || (slash && b == b'/'));
    valid(ns, false) && valid(path, true)
}
pub fn validate_location(l: &SavedLocation) -> Result<(), StoreError> {
    crate::storage::text(&l.id, "Location ID", 128)?;
    crate::storage::text(&l.name, "Location name", 128)?;
    crate::storage::text(&l.scope, "Scope", 256)?;
    crate::storage::text(&l.dimension, "Dimension", 128)?;
    require(l.x.is_finite() && l.y.is_finite() && l.z.is_finite(), "Coordinates must be finite")?;
    require(valid_dimension(&l.dimension), "Invalid dimension")
}
pub fn validate_draft(text: &str) -> Result<(), StoreError> {
    require(!text.chars().all(kotlin_space) && text.encode_utf16().count() <= MAX_TEXT_LENGTH && !text.chars().any(|c| c.is_control() && c != '\n'),
        "Note must contain 1..8192 UTF-16 units; only newline controls allowed")
}
fn validate(note: &LocalNote, scope: &str) -> Result<(), StoreError> {
    require(canonical_uuid(&note.id)? == note.id, "Note ID must be a canonical UUID")?;
    validate_draft(&note.text)?; require(note.time >= 0, "Invalid note time")?;
    if note.kind == LocalNoteKind::Player {
        require(note.player.as_deref() == Some(&note.id), "Player notes must be keyed by UUID")?;
        crate::storage::text(&note.label, "Player label", 128)?;
        require(note.location.is_none(), "Player notes do not contain locations")?;
    } else { require(note.player.is_none() && note.label.is_empty(), "Unexpected player identity")?; }
    require(note.kind != LocalNoteKind::Death || note.location.is_some(), "Death location required")?;
    if let Some(l) = &note.location { validate_location(l)?; require(l.scope == scope, "World changed; reopen notes")?; }
    Ok(())
}

/// A Java 64-hex scope keeps Java's filename. Other coordinator scope keys are
/// reversibly hex-encoded into bounded components; never interpolate an untrusted path.
pub fn notes_path(scope: &str) -> Result<ConfigPath, StoreError> {
    crate::storage::text(scope, "Scope", 256)?;
    let path = if scope.len() == 64 && scope.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
        format!("spotlight/local-notes-{scope}.dat")
    } else {
        let hex: String = scope.as_bytes().iter().map(|b| format!("{b:02x}")).collect();
        let components = hex.as_bytes().chunks(64).map(|s| std::str::from_utf8(s).unwrap()).collect::<Vec<_>>().join("/");
        format!("spotlight/local-notes/{components}/notes.dat")
    };
    Ok(ConfigPath::new(&path)?)
}

pub struct LocalNotes {
    pub scope: String,
    path: ConfigPath,
    records: BTreeMap<String, LocalNote>,
}
impl LocalNotes {
    pub fn load(files: &dyn ConfigFiles, scope: &str) -> Result<Self, StoreError> {
        let path = notes_path(scope)?;
        let records = read_records(files, &path, scope)?;
        Ok(Self { scope: scope.into(), path, records })
    }
    /// Refresh explicitly before editing stale notes. Failure leaves the snapshot untouched.
    pub fn refresh(&mut self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        require(notes_path(&self.scope)? == self.path, "World changed; reopen notes")?;
        self.records = read_records(files, &self.path, &self.scope)?; Ok(())
    }
    pub fn list(&self, kind: LocalNoteKind) -> Vec<LocalNote> {
        let mut result: Vec<_> = self.records.values().filter(|n| n.kind == kind).cloned().collect();
        // Java UUID.compareTo compares each signed 64-bit half.
        let key = |s: &str| { let s = s.replace('-', ""); let id = u128::from_str_radix(&s, 16).unwrap(); ((id >> 64) as i64, id as i64) };
        result.sort_by(|a, b| b.time.cmp(&a.time).then_with(|| key(&a.id).cmp(&key(&b.id)))); result
    }
    pub fn get(&self, id: &str) -> Option<&LocalNote> { self.records.get(id) }
    pub fn put(&mut self, files: &dyn ConfigFiles, note: LocalNote) -> Result<(), StoreError> {
        let _guard = WRITES.lock().map_err(|_| invalid("Notes writer lock poisoned; reopen the client"))?;
        require(notes_path(&self.scope)? == self.path, "World changed; reopen notes")?;
        validate(&note, &self.scope)?;
        let mut next = read_records(files, &self.path, &self.scope)?;
        let existing = next.get(&note.id);
        if existing == Some(&note) { self.records = next; return Ok(()); }
        require(existing == self.records.get(&note.id), "Note changed on disk; refresh before editing. No writes made.")?;
        require(existing.is_none_or(|old| old.kind == note.kind && old.kind != LocalNoteKind::Death),
            "Note ID already in use; existing record preserved")?;
        next.insert(note.id.clone(), note);
        require(next.len() <= MAX_NOTES, "Local notes full (4096); existing records preserved")?;
        let bytes = encode_records(&next, &self.scope)?;
        files.write(&self.path, &bytes)?;
        self.records = next; Ok(())
    }
    pub fn put_world(&mut self, files: &dyn ConfigFiles, text: String, location: Option<SavedLocation>) -> Result<String, StoreError> {
        let id = new_note_id();
        require(!self.records.contains_key(&id), "Note ID collision; retry")?;
        self.put(files, LocalNote { id: id.clone(), kind: LocalNoteKind::World, text, time: now_millis(), location, player: None, label: String::new() })?; Ok(id)
    }
    pub fn put_player(&mut self, files: &dyn ConfigFiles, uuid: &str, label: &str, text: String) -> Result<(), StoreError> {
        let id = canonical_uuid(uuid)?;
        self.put(files, LocalNote { id: id.clone(), kind: LocalNoteKind::Player, text, time: now_millis(), location: None, player: Some(id), label: label.into() })
    }
}
fn read_records(files: &dyn ConfigFiles, path: &ConfigPath, scope: &str) -> Result<BTreeMap<String, LocalNote>, StoreError> {
    let bytes = match files.read(path) { Ok(b) => b, Err(ConfigFileError::NotFound) => return Ok(BTreeMap::new()), Err(e) => return Err(e.into()) };
    // Never rewrite or "repair" unreadable data.
    decode_records(&bytes, scope)
}
fn decode_records(bytes: &[u8], scope: &str) -> Result<BTreeMap<String, LocalNote>, StoreError> {
    require(bytes.len() <= MAX_BYTES, "Local notes exceed 2 MiB")?;
    let mut r = StorageReader::new(bytes);
    require(r.utf()? == MAGIC, "Unknown local notes format")?;
    let count = r.i32()?; require((0..=MAX_NOTES as i32).contains(&count), "Invalid local note count")?;
    let mut records = BTreeMap::new();
    for _ in 0..count {
        let id = canonical_uuid(&r.utf()?)?;
        let kind = LocalNoteKind::parse(&r.utf()?)?; let text = r.utf()?; let time = r.i64()?;
        let player = if r.boolean()? { Some(canonical_uuid(&r.utf()?)?) } else { None };
        let label = r.utf()?;
        let location = if r.boolean()? { Some(SavedLocation { id: r.utf()?, name: r.utf()?, x: r.f64()?, y: r.f64()?, z: r.f64()?, dimension: r.utf()?, scope: scope.into() }) } else { None };
        let note = LocalNote { id: id.clone(), kind, text, time, location, player, label };
        validate(&note, scope)?;
        require(records.insert(id, note).is_none(), "Duplicate local note ID")?;
    }
    r.finish()?; Ok(records)
}
fn encode_records(records: &BTreeMap<String, LocalNote>, scope: &str) -> Result<Vec<u8>, StoreError> {
    require(records.len() <= MAX_NOTES, "Local notes full (4096); existing records preserved")?;
    let mut w = StorageWriter::new(); w.utf(MAGIC)?; w.i32(records.len() as i32);
    for note in records.values() {
        validate(note, scope)?;
        w.utf(&note.id)?; w.utf(note.kind.wire())?; w.utf(&note.text)?; w.i64(note.time);
        w.boolean(note.player.is_some()); if let Some(p) = &note.player { w.utf(p)?; }
        w.utf(&note.label)?; w.boolean(note.location.is_some());
        if let Some(l) = &note.location { w.utf(&l.id)?; w.utf(&l.name)?; w.f64(l.x); w.f64(l.y); w.f64(l.z); w.utf(&l.dimension)?; }
    }
    let bytes = w.finish(); require(bytes.len() <= MAX_BYTES, "Local notes exceed 2 MiB; existing records preserved")?; Ok(bytes)
}

/// Session identity must change on disconnect/reconnect, even to the same server.
#[derive(Default)]
pub struct LocalDeathTransition<T> { session: Option<T>, alive: bool }
impl<T: PartialEq> LocalDeathTransition<T> {
    pub fn new() -> Self { Self { session: None, alive: false } }
    pub fn observe(&mut self, session: Option<T>, now_alive: bool) -> bool {
        let death = session.is_some() && self.session == session && self.alive && !now_alive;
        self.alive = session.is_some() && now_alive; self.session = session; death
    }
}
/// Retains failed death saves across screen changes and disconnects. Keep one in coordinator State.
pub struct LocalDeathRecorder<T> {
    transition: LocalDeathTransition<T>,
    pending: BTreeMap<String, LocalNote>,
    last_failures: Vec<String>,
}
impl<T: PartialEq> LocalDeathRecorder<T> {
    pub fn new() -> Self { Self { transition: LocalDeathTransition::new(), pending: BTreeMap::new(), last_failures: Vec::new() } }
    pub fn pending_count(&self) -> usize { self.pending.len() }
    /// Unknown alive state resets observation, never fabricates a death. Location must be from this tick.
    pub fn observe(&mut self, session: Option<T>, alive: Option<bool>, location: Option<SavedLocation>, cause: Option<&str>, time: i64) -> Result<bool, StoreError> {
        let Some(alive) = alive else { self.transition.observe(None, false); return Ok(false); };
        if !self.transition.observe(session, alive) { return Ok(false); }
        require(self.pending.len() < MAX_NOTES, "Pending death queue full; existing pending records preserved")?;
        let location = location.ok_or_else(|| invalid("Cannot capture client death location: current position/dimension unavailable"))?;
        let cause = cause.filter(|s| !s.chars().all(kotlin_space) && s.encode_utf16().count() <= 512 && !s.chars().any(char::is_control));
        let note = death_note(location, Some(cause.unwrap_or("Unknown")), time)?;
        require(!self.pending.contains_key(&note.id), "Death note ID collision; existing pending records preserved")?;
        self.pending.insert(note.id.clone(), note); Ok(true)
    }
    /// Caller throttles retries (Java: every 100 ticks). Each failure remains pending, keyed to its original scope.
    pub fn flush(&mut self, files: &dyn ConfigFiles) -> Vec<String> {
        let mut failures = Vec::new();
        let mut scopes = BTreeMap::<&str, Vec<&LocalNote>>::new();
        for note in self.pending.values() {
            if let Some(location) = &note.location {
                scopes.entry(&location.scope).or_default().push(note);
            }
        }
        // One read/atomic publish per scope, even after a long outage. An existing
        // different record is never an edit target for a replayed observation.
        let mut confirmed = Vec::new();
        for (scope, notes) in scopes {
            let result = (|| -> Result<(), StoreError> {
                let _guard = WRITES.lock().map_err(|_| invalid("Notes writer lock poisoned; reopen the client"))?;
                let mut store = LocalNotes::load(files, scope)?;
                let mut added = Vec::new();
                let mut collision = false;
                for note in notes {
                    match store.records.get(&note.id) {
                        Some(old) if old == note => confirmed.push(note.id.clone()),
                        Some(_) => collision = true,
                        None => {
                            added.push(note.id.clone());
                            store.records.insert(note.id.clone(), note.clone());
                        }
                    }
                }
                if !added.is_empty() {
                    let bytes = encode_records(&store.records, scope)?;
                    files.write(&store.path, &bytes)?;
                    confirmed.extend(added);
                }
                require(!collision, "Death note ID collision; existing record preserved")
            })();
            if let Err(e) = result {
                let message = format!("Death save not confirmed; retained for retry: {e}");
                if !failures.contains(&message) { failures.push(message); }
            }
        }
        for id in confirmed { self.pending.remove(&id); }
        // Repeated tick retries should not flood the notification history.
        let new = failures.iter().filter(|e| !self.last_failures.contains(e)).cloned().collect();
        self.last_failures = failures;
        new
    }
}

/// Call only after a verified living-to-dead transition; callers retain failed saves for retry.
pub fn death_note(location: SavedLocation, cause: Option<&str>, time: i64) -> Result<LocalNote, StoreError> {
    let note = LocalNote { id: new_note_id(), kind: LocalNoteKind::Death, text: cause.unwrap_or("Death observed locally; cause unavailable").into(), time, location: Some(location.clone()), player: None, label: String::new() };
    validate(&note, &location.scope)?; Ok(note)
}

#[derive(Debug, Clone, Copy)]
pub enum LocalLocationFormat { Coordinates, Dimension, Xaero, JourneyMap }
impl LocalLocationFormat {
    pub fn format(self, l: &SavedLocation) -> Result<String, StoreError> {
        validate_location(l)?;
        let xyz = format!("{} {} {}", plain(l.x), plain(l.y), plain(l.z));
        let (x, y, z) = (l.x.floor() as i64, l.y.floor() as i64, l.z.floor() as i64);
        let name: String = l.name.chars().map(|c| if c.is_alphanumeric() || " _.-".contains(c) { c } else { '_' }).collect();
        Ok(match self {
            Self::Coordinates => xyz,
            Self::Dimension => format!("{xyz} [{}]", l.dimension),
            Self::Xaero => format!("xaero-waypoint:{name}:S:{x}:{y}:{z}:6:false:0:Internal-{}", l.dimension.replace(':', "$")),
            Self::JourneyMap => {
                let dimension = match l.dimension.as_str() { "minecraft:overworld" => 0, "minecraft:the_nether" => -1, "minecraft:the_end" => 1, _ => return Err(invalid("JourneyMap chat export supports vanilla dimensions only; use coordinates + dimension")) };
                format!("[name:{name}, x:{x}, y:{y}, z:{z}, dim:{dimension}]")
            }
        })
    }
}
fn plain(n: f64) -> String { if n == 0. { "0".into() } else { n.to_string() } }
pub fn teleport_command(l: &SavedLocation, current_dimension: &str) -> Result<String, StoreError> {
    validate_location(l)?;
    require((-30_000_000.0..=30_000_000.0).contains(&l.x) && (-30_000_000.0..=30_000_000.0).contains(&l.z) && (-20_000_000.0..=20_000_000.0).contains(&l.y), "Location outside teleport bounds")?;
    let xyz = LocalLocationFormat::Coordinates.format(l)?;
    Ok(if l.dimension == current_dimension { format!("/tp @s {xyz}") } else { format!("/execute in {} run tp @s {xyz}", l.dimension) })
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MarkdownRun { pub text: String, pub bold: bool, pub italic: bool, pub code: bool }
#[derive(Debug, PartialEq, Eq)]
pub struct MarkdownEdit { pub text: String, pub anchor: usize, pub cursor: usize }
fn utf16_boundary(text: &str, index: usize) -> Result<usize, StoreError> {
    let mut units = 0;
    for (byte, c) in text.char_indices() { if units == index { return Ok(byte); } units += c.len_utf16(); }
    if units == index { Ok(text.len()) } else { Err(invalid("Invalid selection or selection splits a Unicode character")) }
}
/// Offsets are UTF-16 units, matching the Java editor contract.
pub fn wrap_markdown(text: &str, anchor: usize, cursor: usize, marker: &str) -> Result<MarkdownEdit, StoreError> {
    require(matches!(marker, "**" | "_"), "Unsupported note marker")?;
    let a = utf16_boundary(text, anchor)?; let c = utf16_boundary(text, cursor)?;
    require(text.encode_utf16().count() + marker.len() * 2 <= MAX_TEXT_LENGTH, "Formatting exceeds 8192 UTF-16 units")?;
    let (start, end) = (a.min(c), a.max(c)); let selected = &text[start..end];
    let formatted = if selected.contains('\n') { selected.split('\n').map(|line| if line.is_empty() { String::new() } else { format!("{marker}{line}{marker}") }).collect::<Vec<_>>().join("\n") } else { format!("{marker}{selected}{marker}") };
    let result = format!("{}{}{}", &text[..start], formatted, &text[end..]);
    require(result.encode_utf16().count() <= MAX_TEXT_LENGTH, "Formatting exceeds 8192 UTF-16 units")?;
    let (anchor, cursor) = if selected.contains('\n') { let start = anchor.min(cursor); let end = start + formatted.encode_utf16().count(); if anchor <= cursor { (start, end) } else { (end, start) } } else { (anchor + marker.len(), cursor + marker.len()) };
    Ok(MarkdownEdit { text: result, anchor, cursor })
}
pub fn parse_markdown(text: &str) -> Vec<MarkdownRun> {
    let mut runs = Vec::new();
    for (index, raw) in text.replace("\r\n", "\n").replace('\r', "\n").split('\n').enumerate() {
        if index > 0 { runs.push(MarkdownRun { text: "\n".into(), bold: false, italic: false, code: false }); }
        let hashes = raw.bytes().take_while(|b| *b == b'#').count();
        let heading = (1..=6).contains(&hashes) && raw.as_bytes().get(hashes) == Some(&b' ');
        let line = if heading { raw[hashes + 1..].into() } else if ["- ", "* ", "+ "].iter().any(|prefix| raw.starts_with(prefix)) { format!("• {}", &raw[2..]) } else { raw.to_owned() };
        inline(&line, heading, false, 0, &mut runs);
    }
    runs
}
fn emit(value: &str, bold: bool, italic: bool, code: bool, runs: &mut Vec<MarkdownRun>) {
    let safe: String = value.replace('\t', "    ").chars().map(|c| if c == '§' || c.is_control() { '\u{fffd}' } else { c }).collect();
    if !safe.is_empty() { runs.push(MarkdownRun { text: safe, bold, italic, code }); }
}
fn closing(text: &str, mut i: usize, marker: &str) -> Option<usize> {
    while i < text.len() {
        let rest = &text[i..];
        if marker != "`" && rest.starts_with('\\') { i += 1; if let Some(c) = text[i..].chars().next() { i += c.len_utf8(); } continue; }
        if rest.starts_with(marker) { return Some(i); }
        if marker != "`" && rest.starts_with('`') { if let Some(end) = text[i + 1..].find('`') { i += end + 2; continue; } }
        i += rest.chars().next().unwrap().len_utf8();
    }
    None
}
fn inline(text: &str, bold: bool, italic: bool, depth: usize, runs: &mut Vec<MarkdownRun>) {
    let mut plain = String::new(); let mut i = 0;
    while i < text.len() {
        let rest = &text[i..]; let c = rest.chars().next().unwrap();
        if c == '\\' { if let Some(next) = rest[1..].chars().next().filter(|c| "\\*_`".contains(*c)) { plain.push(next); i += 1 + next.len_utf8(); continue; } }
        let marker = if rest.starts_with("**") { Some("**") } else if c == '_' { Some("_") } else if c == '`' { Some("`") } else { None };
        if let Some(marker) = marker.filter(|_| depth < 8) {
            if let Some(end) = closing(text, i + marker.len(), marker).filter(|end| *end > i + marker.len()) {
                emit(&plain, bold, italic, false, runs); plain.clear();
                let body = &text[i + marker.len()..end];
                if marker == "`" { emit(body, bold, italic, true, runs); } else { inline(body, bold || marker == "**", italic || marker != "**", depth + 1, runs); }
                i = end + marker.len(); continue;
            }
        }
        plain.push(c); i += c.len_utf8();
    }
    emit(&plain, bold, italic, false, runs);
}

/// Native default-state map colors; no world/chunk reads. Java's base color equals HIGH shade.
pub fn map_colors(host: &dyn mod_api::ClientHost, input: &str) -> Result<String, StoreError> {
    require(input.encode_utf16().count() <= 32768, "Input limit: 32768 characters")?;
    let a: Vec<_> = input.split_ascii_whitespace().collect();
    require((1..=3).contains(&a.len()) && a[0].len() == 7 && a[0].starts_with('#') && a[0][1..].bytes().all(|b| b.is_ascii_hexdigit()), "Use #RRGGBB [count 1..64] [base|low|normal|high|lowest]")?;
    let target = u32::from_str_radix(&a[0][1..], 16).map_err(|_| invalid("Invalid RGB color"))?;
    let count = a.get(1).map_or(Ok(10), |n| n.parse::<usize>().map_err(|_| invalid("Expected integer 1..64")))?;
    require((1..=64).contains(&count), "Expected integer 1..64")?;
    let shade = a.get(2).copied().unwrap_or("base");
    let brightness = match shade { "base" | "high" => 2, "low" => 0, "normal" => 1, "lowest" => 3, _ => return Err(invalid("Shade: base, low, normal, high, lowest")) };
    let mut colors = Vec::new(); let mut unsupported = Vec::new();
    let states = host.block_states();
    for block in host.block_keys() {
        let id = block.id(host);
        let color = host.block_state_default(block).and_then(|state| states.map_color(state));
        let Some(map_id) = color.filter(|id| *id < 64) else { unsupported.push(format!("{id}: default-state map color unavailable")); continue; };
        if map_id == 0 { continue; }
        let Some([r, g, b, alpha]) = states.map_color_rgba((map_id << 2) | brightness) else { unsupported.push(format!("{id}: palette color unavailable")); continue; };
        if alpha == 0 { continue; }
        let rgb = ((r as u32) << 16) | ((g as u32) << 8) | b as u32;
        let distance = crate::calculator::color_distance(target, rgb).map_err(invalid)?;
        colors.push((distance, id, rgb, map_id));
    }
    require(!colors.is_empty(), "No native block map colors available")?;
    colors.sort_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.encode_utf16().cmp(b.1.encode_utf16())));
    let rows = colors.iter().take(count).map(|(distance, id, rgb, map_id)| format!("{id}: #{rgb:06X}; MapColor={map_id}; RGB distance²={distance}")).collect::<Vec<_>>().join("\n");
    let failures = if unsupported.is_empty() { String::new() } else { format!("\n{}", unsupported.iter().take(8).cloned().collect::<Vec<_>>().join("\n")) };
    Ok(format!("{rows}\nNative MapColor from DEFAULT block state; SDK context-independent metadata, not a world sample. Transparent NONE excluded. Euclidean sRGB, not perceptual distance. Shade={shade}; no textures, biome tint, height/water shading, alternate states or buildability filter.\n{} blocks with unavailable metadata skipped.{failures}", unsupported.len()))
}

const BREW_RULE_LIMIT: usize = 8192;
const POTION_CONTENTS: &str = "minecraft:potion_contents";

fn brewing_target(input: &str) -> Result<(&str, String), String> {
    if input.encode_utf16().take(257).count() > 256 {
        return Err("Potion target limit: 256 characters".into());
    }
    let text = input.trim_matches(kotlin_space);
    let (container, id) = text.split_once('@').unwrap_or(("potion", text));
    if id.contains('@') {
        return Err("Use [potion|splash_potion|lingering_potion@]potion_id".into());
    }
    if !matches!(container, "potion" | "splash_potion" | "lingering_potion") {
        return Err("Container: potion, splash_potion, lingering_potion".into());
    }
    let id = mod_api::Identifier::parse(id).map_err(|_| "Invalid potion ID")?;
    if id.path().is_empty() { return Err("Invalid potion ID".into()); }
    Ok((container, id.to_string()))
}

// The SDK accepts both the shorthand string and the full PotionContents compound.
// Normalize only the potion ID: custom effects, color, name and other components remain significant.
fn potion_contents(value: &mod_api::Tag) -> Result<(Option<String>, mod_api::Tag), String> {
    use mod_api::Tag;
    let raw = match value {
        Tag::String(s) => s,
        Tag::Compound(_) => match value.get("potion") {
            Some(Tag::String(s)) => s,
            None => return Ok((None, value.clone())),
            _ => return Err("Invalid potion component".into()),
        },
        _ => return Err("Invalid potion component".into()),
    };
    let name = raw.to_string().map_err(|_| "Invalid potion component")?;
    let id = mod_api::Identifier::parse(&name).map_err(|_| "Invalid potion component")?;
    if id.path().is_empty() { return Err("Invalid potion component".into()); }
    let id = id.to_string();
    let mut contents = match value { Tag::Compound(map) => map.clone(), _ => mod_api::Compound::new() };
    contents.insert("potion".into(), Tag::String(id.as_str().into()));
    Ok((Some(id), Tag::Compound(contents)))
}

fn matches_potion(predicate: &mod_api::PotionIngredient, potion: Option<&str>) -> bool {
    predicate.potions.as_ref().is_none_or(|allowed| {
        potion.is_some_and(|id| allowed.iter().any(|p| p == id || (!p.contains(':') && id.strip_prefix("minecraft:") == Some(p))))
    })
}

fn default_reagents(host: &dyn mod_api::ClientHost, ingredient: &mod_api::Ingredient)
    -> Result<Vec<mod_api::ItemKey>, &'static str>
{
    match ingredient.item_keys(host) {
        Ok(keys) if keys.len() <= 256 => Ok(keys.to_vec()),
        Ok(_) => Err("Reagent alternatives exceed 256"),
        // Component predicates cannot be reduced to a key set. The ordered display
        // alternatives are candidates only; every stack must still pass SDK test().
        Err(mod_api::IngredientKeysError::NotEnumerable) if !ingredient.order.is_empty() => {
            ingredient.order.iter().map(|name| {
                mod_api::Identifier::parse(name).ok().and_then(|id| host.item_key(&id))
                    .ok_or("Unknown default reagent")
            }).collect()
        }
        Err(_) => Err("Default reagents not enumerable"),
    }
}

fn brew_label(item: &str, potion: Option<&str>) -> String {
    match potion { Some(id) => format!("{item}@{id}"), None => item.into() }
}

struct BrewRule<'a> {
    input: &'a mod_api::PotionIngredient,
    result: &'a mod_api::ItemStack,
    potion: Option<String>,
    key: mod_api::ItemResource,
    step: String,
}

// The path contains recipe indices, not copied stacks. Each fixed output only needs to
// enter the queue once, even when a recipe accepts several bottles or reagents.
fn shortest_brew<'a, K: Eq + std::hash::Hash>(
    start: &'a K,
    target: &K,
    rules: usize,
    mut next: impl FnMut(Option<usize>, usize) -> Option<&'a K>,
) -> Result<(Option<Vec<usize>>, usize, bool), String> {
    use std::collections::{HashSet, VecDeque};
    let mut visited = HashSet::from([start]);
    let mut queue = VecDeque::from([(start, Vec::<usize>::new())]);
    let mut remaining: Vec<_> = (0..rules).collect();
    let mut depth_limited = false;
    let mut checks = 0;
    while let Some((current, path)) = queue.pop_front() {
        if current == target { return Ok((Some(path), visited.len(), depth_limited)); }
        if path.len() >= 16 { depth_limited = true; continue; }
        let mut unmatched = Vec::new();
        for index in remaining {
            checks += 1;
            // Synchronous input hook: also bound failed concrete SDK predicate calls.
            if checks > 65_536 { return Err("Brewing search exceeds 65536 input checks".into()); }
            let Some(output) = next(path.last().copied(), index) else {
                unmatched.push(index);
                continue;
            };
            if !visited.insert(output) { continue; }
            if visited.len() > 4096 {
                return Err("Brewing search exceeds 4096 states; target unsupported by bounded search".into());
            }
            let mut steps = path.clone();
            steps.push(index);
            queue.push_back((output, steps));
        }
        remaining = unmatched;
    }
    Ok((None, visited.len(), depth_limited))
}

/// Resolve on explicit palette activation, in a client world. Only SDK-published typed
/// rules are eligible; no hardcoded recipes or assumptions about server-side brewing.
pub fn brewing_path(host: &dyn mod_api::ClientHost, input: &str) -> Result<String, String> {
    use mod_api::{ComponentId, Identifier, ItemResource, ItemStack, RecipeRule, Tag};
    const WATER: &str = "minecraft:water";
    let (container, potion) = brewing_target(input)?;
    if host.local_player().is_none() { return Err("Join a world to read local brewing recipes".into()); }
    if host.registry_entry("minecraft:potion", WATER).is_none() {
        return Err("Potion registry or minecraft:water unavailable".into());
    }
    if host.registry_entry("minecraft:potion", &potion).is_none() {
        return Err(format!("Unknown potion: {potion}"));
    }
    let component = ComponentId::new(POTION_CONTENTS).unwrap();
    let bottle = |container: &str, potion: &str| -> Result<ItemResource, String> {
        let id = Identifier::from_parts("minecraft", container).map_err(|_| "Invalid potion container")?;
        let item = host.item_key(&id).ok_or_else(|| format!("Unknown item: {id}"))?;
        ItemResource::of(&ItemStack::of(item)).with_component(host, &component,
            Tag::compound([("potion", Tag::String(potion.into()))]))
            .map_err(|_| format!("Cannot construct {id}@{potion}"))
    };
    let start = bottle("potion", WATER)?;
    let target = bottle(container, &potion)?;
    let recipes = host.recipes_of_type("minecraft:brewing");
    if recipes.len() > BREW_RULE_LIMIT { return Err("Brewing recipe limit: 8192".into()); }
    let mut rules = Vec::new();
    let mut rejected = Vec::new();
    let mut alternatives = 0;
    let mut tested = 0;
    for recipe in recipes.iter() {
        let mut decode = || -> Result<BrewRule<'_>, &'static str> {
            let Some(RecipeRule::Brewing { input, reagent, result }) = &recipe.rule else {
                return Err("No typed brewing rule");
            };
            for predicate in [input, reagent] {
                if predicate.ingredient.items.len() > 256 || predicate.ingredient.order.len() > 256 {
                    return Err("Ingredient alternatives exceed 256");
                }
                if predicate.potions.as_ref().is_some_and(|ids| ids.len() > 4096) {
                    return Err("Potion alternatives exceed 4096");
                }
            }
            let keys = default_reagents(host, &reagent.ingredient)?;
            tested += keys.len();
            if tested > 65_536 { return Err("Default reagent check limit exceeded"); }
            let mut accepted = 0;
            let mut label = None;
            for &key in keys.iter() {
                let stack = ItemStack::of(key);
                if !reagent.ingredient.test(host, &stack) { continue; }
                let contents = ItemResource::of(&stack).value(host, &component);
                let id = contents.as_ref().map(potion_contents).transpose()
                    .map_err(|_| "Invalid default reagent potion")?.and_then(|(id, _)| id);
                if !matches_potion(reagent, id.as_deref()) { continue; }
                let item = key.id(host);
                if item == "minecraft:air" { continue; }
                accepted += 1;
                label.get_or_insert_with(|| brew_label(&item, id.as_deref()));
            }
            let label = label.ok_or("No default-stack reagent accepted")?;
            if alternatives + accepted > BREW_RULE_LIMIT { return Err("Brewing rule limit: 8192 reagent alternatives"); }
            let item = result.item().id(host);
            if item == "minecraft:air" { return Err("Empty brewing output"); }
            let mut key = ItemResource::of(result);
            let mut potion = None;
            if let Some(contents) = key.value(host, &component) {
                let (id, normalized) = potion_contents(&contents).map_err(|_| "Invalid output potion")?;
                potion = id;
                key = key.with_component(host, &component, normalized).map_err(|_| "Invalid output components")?;
            }
            alternatives += accepted;
            let output = brew_label(&item, potion.as_deref());
            Ok(BrewRule { input, result, potion, key, step: format!("+ {label} => {output} [{}]", recipe.id) })
        };
        match decode() {
            Ok(rule) => rules.push(rule),
            Err(reason) => rejected.push(format!("{}: {reason}", recipe.id)),
        }
        if tested > 65_536 { return Err("Brewing search exceeds 65536 default reagent checks".into()); }
    }
    if rules.is_empty() {
        return Err(format!("No native local brewing rules decoded; {}", rejected[..rejected.len().min(3)].join(", ")));
    }
    let (path, visited, limited) = shortest_brew(&start, &target, rules.len(), |previous, index| {
        let (stack, id) = match previous {
            None => (start.as_stack(), Some(WATER)),
            Some(i) => (rules[i].result, rules[i].potion.as_deref()),
        };
        let rule = &rules[index];
        (matches_potion(rule.input, id) && rule.input.ingredient.test(host, stack)).then_some(&rule.key)
    })?;
    let route = match path {
        Some(path) if path.is_empty() => "Already water; no brewing needed.".into(),
        Some(path) => {
            let steps = path.iter().map(|&i| rules[i].step.as_str()).collect::<Vec<_>>().join("\n");
            format!("{steps}\n{} shortest ingredient steps; vanilla nominal {}s; 1 reagent/step for up to 3 bottles; 1 blaze powder powers 20 operations.", path.len(), path.len() * 20)
        }
        None => format!("No path in local recipes{}. Visited {visited} states.", if limited { " within 16 steps" } else { "" }),
    };
    let mut output = format!("Start: minecraft:potion@{WATER}\nTarget: minecraft:{container}@{potion}\n{route}\nSDK client-visible brewing recipes; server rules may differ. Bound: 16 steps, 4096 states, 8192 reagent alternatives; default reagent stacks only.\n{} brewing recipes skipped.", rejected.len());
    for reason in rejected.iter().take(8) { output.push('\n'); output.push_str(reason); }
    Ok(output)
}

/// Validates user-supplied PNG bytes without decoding/decompressing them.
/// The SDK cannot enumerate/read/rename vanilla screenshot files; never bypass its file service.
pub fn png_dimensions(bytes: &[u8]) -> Result<(u32, u32), StoreError> {
    require((24..=32 * 1024 * 1024).contains(&bytes.len()), "PNG must be at most 32 MiB")?;
    require(&bytes[..8] == b"\x89PNG\r\n\x1a\n" && &bytes[12..16] == b"IHDR", "Invalid PNG header")?;
    let width = u32::from_be_bytes(bytes[16..20].try_into().unwrap()); let height = u32::from_be_bytes(bytes[20..24].try_into().unwrap());
    require((1..=16384).contains(&width) && (1..=16384).contains(&height) && width as u64 * height as u64 <= 32_000_000, "PNG too large to preview")?; Ok((width, height))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;
    use mod_api::{ConfigEntry, ConfigStat};
    #[derive(Default)]
    struct Files { data: RefCell<BTreeMap<String, Vec<u8>>>, fail: RefCell<bool> }
    impl ConfigFiles for Files {
        fn read(&self, p: &ConfigPath) -> Result<Vec<u8>, ConfigFileError> { self.data.borrow().get(p.as_str()).cloned().ok_or(ConfigFileError::NotFound) }
        fn write(&self, p: &ConfigPath, bytes: &[u8]) -> Result<(), ConfigFileError> { if *self.fail.borrow() { return Err(ConfigFileError::NotFound); } self.data.borrow_mut().insert(p.as_str().into(), bytes.into()); Ok(()) }
        fn list(&self, _: &ConfigPath, _: Option<&str>, _: u32) -> Result<Vec<ConfigEntry>, ConfigFileError> { Ok(vec![]) }
        fn stat(&self, _: &ConfigPath) -> Result<Option<ConfigStat>, ConfigFileError> { Ok(None) }
        fn delete(&self, _: &ConfigPath) -> Result<(), ConfigFileError> { panic!("Notes never delete files") }
    }
    fn location() -> SavedLocation { SavedLocation { id: "here".into(), name: "Home:§".into(), x: -0.5, y: 64., z: -513., dimension: "minecraft:overworld".into(), scope: "server:25565".into() } }
    fn note(id: u128) -> LocalNote { LocalNote { id: uuid_string(id), kind: LocalNoteKind::World, text: "# Note\n**literal** 😀".into(), time: 123, location: Some(location()), player: None, label: String::new() } }
    #[test]
    fn brewing_rejects_invalid_input_and_menus_before_world_reads() {
        struct Menu;
        impl mod_api::Host for Menu {}
        mod_api::impl_host_areas!(Menu);
        impl mod_api::ClientHost for Menu {}
        mod_api::impl_client_host_areas!(Menu, except(menus));
        impl mod_api::prelude::MenusClientHost for Menu {
            fn local_player(&self) -> Option<mod_api::PlayerRef> { None }
        }
        assert_eq!(brewing_path(&Menu, "bad potion").unwrap_err(), "Invalid potion ID");
        assert_eq!(brewing_path(&Menu, "water").unwrap_err(), "Join a world to read local brewing recipes");
    }

    #[test]
    fn brewing_targets_are_bounded_and_namespaced() {
        assert_eq!(brewing_target(" water ").unwrap(), ("potion", "minecraft:water".into()));
        assert_eq!(brewing_target("splash_potion@long_swiftness").unwrap(),
            ("splash_potion", "minecraft:long_swiftness".into()));
        assert_eq!(brewing_target("lingering_potion@test:potions/a").unwrap(),
            ("lingering_potion", "test:potions/a".into()));
        for bad in ["", "potion@", "water@water", "potion@a@b", "@water", "Bad", "a:b:c", "a b", "a:"] {
            assert!(brewing_target(bad).is_err(), "{bad}");
        }
        assert!(brewing_target(&"a".repeat(256)).is_ok());
        assert_eq!(brewing_target(&"😀".repeat(129)).unwrap_err(), "Potion target limit: 256 characters");
    }

    #[test]
    fn brewing_predicates_and_component_identity() {
        use mod_api::{Ingredient, PotionIngredient, Tag};
        let water = Tag::String("minecraft:water".into());
        let (id, simple) = potion_contents(&Tag::String("water".into())).unwrap();
        assert_eq!(id.as_deref(), Some("minecraft:water"));
        assert_eq!(simple, Tag::compound([("potion", water.clone())]));
        let tinted = Tag::compound([("potion", water), ("custom_color", Tag::Int(42))]);
        let (tinted_id, full) = potion_contents(&tinted).unwrap();
        assert_eq!(id, tinted_id);
        assert_ne!(simple, full);
        assert_eq!(full, tinted);
        let mut predicate = PotionIngredient::new(Ingredient::of(vec![]), Some(vec!["water".into()]));
        assert!(matches_potion(&predicate, id.as_deref()));
        assert!(!matches_potion(&predicate, Some("other:water")));
        assert!(!matches_potion(&predicate, None)); // ordinary default reagent without potion contents
        predicate.potions = Some(vec![]);
        assert!(!matches_potion(&predicate, id.as_deref()));
        predicate.potions = None;
        assert!(matches_potion(&predicate, None));
        assert!(potion_contents(&Tag::compound([("potion", Tag::Int(7))])).is_err());
        assert_eq!(potion_contents(&Tag::compound([("custom_color", Tag::Int(1))])).unwrap().0, None);
    }

    #[test]
    fn brewing_search_is_shortest_stable_and_cycle_safe() {
        // Two routes, one cycle, one duplicate, one disconnected target.
        let edges = [(0, 1), (1, 2), (2, 4), (0, 3), (3, 4), (1, 0), (0, 3), (5, 6)];
        let search = |target| shortest_brew(&0, &target, edges.len(), |previous, i| {
            let from = previous.map_or(0, |p| edges[p].1);
            (from == edges[i].0).then_some(&edges[i].1)
        }).unwrap();
        assert_eq!(search(0), (Some(vec![]), 1, false));
        assert_eq!(search(4).0, Some(vec![3, 4]));
        assert_eq!(search(6), (None, 5, false));
    }

    #[test]
    fn brewing_depth_state_and_work_limits() {
        let outputs: Vec<_> = (1..=4096).collect();
        let chain = |target| shortest_brew(&0, &target, 17, |previous, i| {
            (previous.map_or(0, |p| outputs[p]) == i).then_some(&outputs[i])
        }).unwrap();
        assert_eq!(chain(16).0.unwrap().len(), 16);
        assert_eq!(chain(17), (None, 17, true));
        assert!(shortest_brew(&0, &5000, 4096, |_, i| Some(&outputs[i])).unwrap_err().contains("4096 states"));
        let work = shortest_brew(&0, &5000, outputs.len(), |previous, i| {
            (previous.map_or(0, |p| outputs[p]) == i / 2).then_some(&outputs[i])
        });
        assert!(work.unwrap_err().contains("65536 input checks"));
    }

    #[test]
    fn persistence_merge_conflict_and_fail_closed() {
        let files = Files::default(); let scope = "server:25565";
        let mut a = LocalNotes::load(&files, scope).unwrap(); let mut b = LocalNotes::load(&files, scope).unwrap();
        a.put(&files, note(1)).unwrap(); b.put(&files, note(2)).unwrap();
        assert_eq!(LocalNotes::load(&files, scope).unwrap().list(LocalNoteKind::World).len(), 2);
        let mut stale = note(1); stale.text = "stale".into(); a.put(&files, stale.clone()).unwrap();
        assert!(b.put(&files, note(1)).is_err());
        a.refresh(&files).unwrap(); b.refresh(&files).unwrap();
        stale.text = "newer".into(); a.put(&files, stale).unwrap(); let before = files.data.borrow().clone();
        assert!(b.put(&files, note(1)).is_err()); assert_eq!(*files.data.borrow(), before);
        *files.fail.borrow_mut() = true; assert!(a.put(&files, note(3)).is_err()); assert!(a.get(&uuid_string(3)).is_none());
        *files.fail.borrow_mut() = false;
        let path = notes_path(scope).unwrap(); files.write(&path, b"corrupt").unwrap();
        assert!(a.put(&files, note(4)).is_err()); assert_eq!(files.read(&path).unwrap(), b"corrupt");
    }
    #[test]
    fn death_retries_survive_disconnect_without_duplicates_or_cross_scope_writes() {
        let files = Files::default();
        let mut recorder = LocalDeathRecorder::new();
        assert!(!recorder.observe(Some(1), Some(false), None, None, 1).unwrap());
        recorder.observe(Some(1), Some(true), None, None, 2).unwrap();
        assert!(recorder.observe(Some(1), Some(false), Some(location()), Some("bad\nsource"), 3).unwrap());
        assert!(!recorder.observe(Some(1), Some(false), Some(location()), None, 4).unwrap());
        *files.fail.borrow_mut() = true;
        assert_eq!(recorder.flush(&files).len(), 1);
        assert!(recorder.flush(&files).is_empty()); // no repeated notification
        assert_eq!(recorder.pending_count(), 1);
        assert!(files.data.borrow().is_empty());
        recorder.observe(None, None, None, None, 5).unwrap();
        recorder.observe(Some(2), Some(true), None, None, 6).unwrap();
        let mut other = location(); other.scope = "other".into();
        recorder.observe(Some(2), Some(false), Some(other), Some("fall"), 7).unwrap();
        *files.fail.borrow_mut() = false;
        let path = notes_path("server:25565").unwrap();
        files.write(&path, b"corrupt").unwrap();
        assert_eq!(recorder.flush(&files).len(), 1);
        assert_eq!(recorder.pending_count(), 1);
        assert_eq!(files.read(&path).unwrap(), b"corrupt");
        let saved = LocalNotes::load(&files, "other").unwrap().list(LocalNoteKind::Death);
        assert_eq!(saved.len(), 1); assert_eq!(saved[0].text, "fall");
        files.data.borrow_mut().remove(path.as_str());
        assert!(recorder.flush(&files).is_empty());
        assert_eq!(recorder.pending_count(), 0);
        assert!(recorder.flush(&files).is_empty());
        let saved = LocalNotes::load(&files, "server:25565").unwrap().list(LocalNoteKind::Death);
        assert_eq!(saved.len(), 1); assert_eq!(saved[0].time, 3); assert_eq!(saved[0].text, "Unknown");
    }

    #[test]
    fn queued_deaths_publish_together_after_write_recovers() {
        let files = Files::default();
        let mut recorder = LocalDeathRecorder::new();
        for time in 1..=4 {
            recorder.observe(Some(1), Some(true), None, None, time).unwrap();
            recorder.observe(Some(1), Some(false), Some(location()), None, time).unwrap();
        }
        *files.fail.borrow_mut() = true;
        assert_eq!(recorder.flush(&files).len(), 1);
        assert_eq!(recorder.pending_count(), 4);
        let mut other = LocalNotes::load(&files, "server:25565").unwrap();
        *files.fail.borrow_mut() = false;
        other.put(&files, note(1)).unwrap();
        assert!(recorder.flush(&files).is_empty());
        assert_eq!(recorder.pending_count(), 0);
        other.refresh(&files).unwrap();
        assert_eq!(other.get(&uuid_string(1)), Some(&note(1)));
        let deaths = other.list(LocalNoteKind::Death);
        assert_eq!(deaths.iter().map(|n| n.time).collect::<Vec<_>>(), [4, 3, 2, 1]);
    }

    #[test]
    fn death_retry_conflict_and_already_published_write() {
        let files = Files::default();
        let mut recorder = LocalDeathRecorder::new();
        recorder.observe(Some(1), Some(true), None, None, 1).unwrap();
        recorder.observe(Some(1), Some(false), Some(location()), None, 2).unwrap();
        let pending = recorder.pending.values().next().unwrap().clone();
        let mut store = LocalNotes::load(&files, "server:25565").unwrap();
        let mut collision = pending.clone(); collision.text = "Different existing record".into();
        store.put(&files, collision.clone()).unwrap();
        assert_eq!(recorder.flush(&files).len(), 1);
        assert_eq!(recorder.pending_count(), 1);
        store.refresh(&files).unwrap();
        assert_eq!(store.get(&pending.id), Some(&collision));
        // A host may report failure after publication. Recognize the exact record without rewriting.
        files.data.borrow_mut().clear();
        let mut store = LocalNotes::load(&files, "server:25565").unwrap();
        store.put(&files, pending).unwrap();
        *files.fail.borrow_mut() = true;
        assert!(recorder.flush(&files).is_empty());
        assert_eq!(recorder.pending_count(), 0);
    }

    #[test]
    fn failed_player_edit_does_not_advance_conflict_snapshot() {
        let files = Files::default();
        let id = uuid_string(42);
        let mut a = LocalNotes::load(&files, "server:25565").unwrap();
        a.put_player(&files, &id, "Player", "original".into()).unwrap();
        let mut b = LocalNotes::load(&files, "server:25565").unwrap();
        *files.fail.borrow_mut() = true;
        assert!(a.put_player(&files, &id, "Player", "draft".into()).is_err());
        assert_eq!(a.get(&id).unwrap().text, "original");
        *files.fail.borrow_mut() = false;
        b.put_player(&files, &id, "Player", "concurrent edit".into()).unwrap();
        assert!(a.put_player(&files, &id, "Player", "draft".into()).is_err());
        a.refresh(&files).unwrap();
        assert_eq!(a.get(&id).unwrap().text, "concurrent edit");
        a.put_player(&files, &id, "Player", "merged".into()).unwrap();
        assert_eq!(LocalNotes::load(&files, "server:25565").unwrap().get(&id).unwrap().text, "merged");
    }

    #[test]
    fn wire_validation_and_scope_isolation() {
        let mut records = BTreeMap::new(); records.insert(uuid_string(1), note(1));
        let encoded = encode_records(&records, "server:25565").unwrap();
        assert_eq!(decode_records(&encoded, "server:25565").unwrap(), records);
        assert!(encode_records(&records, "other").is_err());
        let mut trailing = encoded.clone(); trailing.push(0); assert!(decode_records(&trailing, "server:25565").is_err());
        assert!(decode_records(&encoded[..encoded.len()-1], "server:25565").is_err());
        let files = Files::default(); let mut store = LocalNotes::load(&files, "server:25565").unwrap();
        store.put_player(&files, "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA", "Label", "private".into()).unwrap();
        assert_eq!(store.list(LocalNoteKind::Player)[0].id, "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        assert!(LocalNotes::load(&files, "other").unwrap().list(LocalNoteKind::Player).is_empty());
        store.scope = "other".into();
        assert!(store.refresh(&files).is_err());
        assert!(store.put_player(&files, &uuid_string(2), "Other", "wrong scope".into()).is_err());
        assert_eq!(LocalNotes::load(&files, "server:25565").unwrap().list(LocalNoteKind::Player).len(), 1);
        assert_ne!(notes_path("../a").unwrap(), notes_path("a").unwrap());
        assert_eq!(notes_path(&"a".repeat(64)).unwrap().as_str(), format!("spotlight/local-notes-{}.dat", "a".repeat(64)));
        for s in ["", " \n", "bad\t", "bad\r", "bad\u{85}"] { assert!(validate_draft(s).is_err()); }
        assert!(validate_draft(&"😀".repeat(4096)).is_ok()); assert!(validate_draft(&"😀".repeat(4097)).is_err());
    }
    #[test]
    fn markdown_is_literal_and_selection_is_utf16() {
        let runs = parse_markdown("# Title\n- **bold _italic_** `a_b` \\_x_ <script> §a\t");
        assert!(runs[0].bold); assert!(runs.iter().any(|r| r.bold && r.italic && r.text == "italic"));
        assert!(runs.iter().any(|r| r.code && r.text == "a_b"));
        let plain: String = runs.iter().map(|r| r.text.as_str()).collect();
        assert!(plain.contains("<script>")); assert!(!plain.contains('§')); assert!(!plain.contains('\t'));
        assert_eq!(wrap_markdown("😀x", 2, 3, "**").unwrap(), MarkdownEdit { text: "😀**x**".into(), anchor: 4, cursor: 5 });
        assert!(wrap_markdown("😀", 1, 2, "_").is_err());
        let edit = wrap_markdown("a\n\nb", 4, 0, "_").unwrap(); assert_eq!(edit.text, "_a_\n\n_b_"); assert_eq!((edit.anchor, edit.cursor), (8, 0));
        let edit = wrap_markdown("", 0, 0, "**").unwrap(); assert_eq!((edit.anchor, edit.cursor), (2, 2));
    }
    #[test]
    fn death_transition_and_coordinate_formats() {
        let mut state = LocalDeathTransition::new();
        assert!(!state.observe(Some(1), false)); assert!(!state.observe(Some(1), true)); assert!(state.observe(Some(1), false));
        assert!(!state.observe(Some(1), false)); assert!(!state.observe(None, false)); assert!(!state.observe(Some(2), false));
        let l = location(); assert_eq!(LocalLocationFormat::Coordinates.format(&l).unwrap(), "-0.5 64 -513");
        assert!(LocalLocationFormat::Xaero.format(&l).unwrap().contains(":-1:64:-513:"));
        assert_eq!(LocalLocationFormat::JourneyMap.format(&l).unwrap(), "[name:Home__, x:-1, y:64, z:-513, dim:0]");
        let mut custom = l.clone(); custom.dimension = "test:dimension".into(); assert!(LocalLocationFormat::JourneyMap.format(&custom).is_err());
        assert_eq!(teleport_command(&custom, "minecraft:overworld").unwrap(), "/execute in test:dimension run tp @s -0.5 64 -513");
        assert!(death_note(l, None, 1).is_ok()); assert!(death_note(custom, Some(""), 1).is_err());
    }
    #[test]
    fn png_headers_are_bounded() {
        assert!(png_dimensions(&[]).is_err()); let mut b = vec![0; 24]; b[..8].copy_from_slice(b"\x89PNG\r\n\x1a\n"); b[12..16].copy_from_slice(b"IHDR");
        b[16..20].copy_from_slice(&1920_u32.to_be_bytes()); b[20..24].copy_from_slice(&1080_u32.to_be_bytes()); assert_eq!(png_dimensions(&b).unwrap(), (1920, 1080));
        b[16..20].copy_from_slice(&u32::MAX.to_be_bytes()); assert!(png_dimensions(&b).is_err());
    }
}
