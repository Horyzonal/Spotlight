//! Typed stores over the SDK `ConfigFiles` service (phase2 §6).
//!
//! Kotlin compatibility: `spotlight-*.dat` files keep the exact CoreStorage wire
//! format (Java `DataOutputStream`, big-endian, modified UTF-8), magic strings,
//! record caps and validation from core/CommandSettings.kt:125-168.
//! `ConfigFiles::write` is already an atomic replace, so Kotlin's temp+fsync+
//! ATOMIC_MOVE dance is handled by the host; load failures never overwrite the
//! original and drop a recovery copy (`spotlight-<name>-recovery-<id>.dat`).
//!
//! Deviations (documented per plan):
//! - Vault/kits: no ItemStack codec or NBT stack codec on Horizon → stacks are
//!   stored as `id + count + components-string` (opaque SNBT text, never parsed
//!   here) in a versioned CoreStorage container at `item-storage/vault.dat`
//!   under `data_files()`. Kotlin's compressed `vault.nbt` is never rewritten.
//! - Properties files: minimal java.util.Properties subset (see `parse_properties`).
//! - put/remove mutate memory only; callers persist explicitly with `save`.
//!


use std::collections::BTreeMap;
use std::time::{SystemTime, UNIX_EPOCH};

use mod_api::{ConfigEntryKind, ConfigFileError, ConfigFiles, ConfigPath};

pub const MAX_BYTES: usize = 2 * 1024 * 1024; // CoreStorage.MAX_BYTES
const SETTINGS_MAX_BYTES: u64 = 65536;
const VAULT_MAX_BYTES: usize = 16 * 1024 * 1024; // ItemVault.MAX_BYTES
const VAULT_DISK_CAP: u64 = 256 * 1024 * 1024;
const VAULT_HISTORY: usize = 100;
const VAULT_DIR: &str = "item-storage";
const MAX_LOCATIONS: usize = 4096;
const MAX_MACROS: usize = 1024;
const MAX_TEMPLATE: usize = 32768; // UTF-16 code units, MacroTemplates.MAX_LENGTH
const MAX_LAYERS: usize = 20; // CreativeBanner.MAX_LAYERS
const MAX_HISTORY: usize = 50; // BannerStore.MAX_HISTORY
const MAX_FAVORITES: usize = 128;
const MAX_RECENT: usize = 60;
// Raise when real vaults need more (data root allows 64 MiB per file).
const MAX_PAGES: usize = 4096;
const MAX_KITS: usize = 1024;
const MAX_ARCHIVE: usize = 65536;
const PAGE_SLOTS: u8 = 54; // container slots 0..53
const KIT_SLOTS: u8 = 41; // inventory slots 0..40
const COMPONENTS_MAX: usize = 65536;

pub const LOCATIONS_FILE: &str = "spotlight-locations.dat";
pub const MACROS_FILE: &str = "spotlight-macros.dat";
pub const BANNERS_FILE: &str = "spotlight-banners.dat";
pub const SETTINGS_FILE: &str = "spotlight/settings.properties";
pub const COMMANDS_FILE: &str = "spotlight-commands.dat";
pub const MUSIC_FILE: &str = "spotlight/music.properties";
pub const PREFS_FILE: &str = "spotlight.properties";
/// data_files() root (paths omit the mod id).
pub const VAULT_FILE: &str = "item-storage/vault.dat";

pub const DYE_COLORS: [&str; 16] = [
    "WHITE", "ORANGE", "MAGENTA", "LIGHT_BLUE", "YELLOW", "LIME", "PINK", "GRAY",
    "LIGHT_GRAY", "CYAN", "PURPLE", "BLUE", "BROWN", "GREEN", "RED", "BLACK",
];

#[derive(Debug)]
pub enum StoreError {
    Io(ConfigFileError),
    Invalid(String),
}

impl std::fmt::Display for StoreError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            StoreError::Io(e) => write!(f, "{e}"),
            StoreError::Invalid(m) => f.write_str(m),
        }
    }
}

impl std::error::Error for StoreError {}

impl From<ConfigFileError> for StoreError {
    fn from(e: ConfigFileError) -> Self {
        StoreError::Io(e)
    }
}

fn invalid(msg: impl Into<String>) -> StoreError {
    StoreError::Invalid(msg.into())
}

fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

/// CoreStorage.text: non-blank, ≤limit UTF-16 chars, no ISO control chars.
pub fn text(value: &str, label: &str, limit: usize) -> Result<(), StoreError> {
    if value.is_empty()
        || value.chars().all(char::is_whitespace)
        || utf16_len(value) > limit
        || value.chars().any(char::is_control)
    {
        return Err(invalid(format!(
            "{label} must contain 1..{limit} characters without control characters"
        )));
    }
    Ok(())
}

fn count(value: i32, limit: usize) -> Result<usize, StoreError> {
    if value < 0 || value as usize > limit {
        return Err(invalid(format!("Invalid record count (maximum {limit})")));
    }
    Ok(value as usize)
}

fn is_uuid(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() == 36
        && [8, 13, 18, 23].iter().all(|&i| b[i] == b'-')
        && b.iter()
            .enumerate()
            .all(|(i, &c)| matches!(i, 8 | 13 | 18 | 23) || c.is_ascii_hexdigit())
}

// ---------------------------------------------------------------------------
// Java DataInput/DataOutput wire format (big-endian, modified UTF-8)
// ---------------------------------------------------------------------------

/// Java modified UTF-8: NUL → C0 80, supplementary chars → CESU-8 surrogate pairs.
fn mutf8_encode(s: &str, out: &mut Vec<u8>) {
    for unit in s.encode_utf16() {
        match unit {
            0 => out.extend_from_slice(&[0xC0, 0x80]),
            0x01..=0x7F => out.push(unit as u8),
            0x80..=0x7FF => out.extend_from_slice(&[
                0xC0 | (unit >> 6) as u8,
                0x80 | (unit & 0x3F) as u8,
            ]),
            _ => out.extend_from_slice(&[
                0xE0 | (unit >> 12) as u8,
                0x80 | ((unit >> 6) & 0x3F) as u8,
                0x80 | (unit & 0x3F) as u8,
            ]),
        }
    }
}

fn mutf8_decode(bytes: &[u8]) -> Result<String, StoreError> {
    let mut units: Vec<u16> = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        let b = bytes[i];
        let (unit, adv) = if b < 0x80 {
            (b as u16, 1)
        } else if b & 0xE0 == 0xC0 {
            if i + 1 >= bytes.len() || bytes[i + 1] & 0xC0 != 0x80 {
                return Err(invalid("Malformed modified UTF-8"));
            }
            ((((b & 0x1F) as u16) << 6) | (bytes[i + 1] & 0x3F) as u16, 2)
        } else if b & 0xF0 == 0xE0 {
            if i + 2 >= bytes.len() || bytes[i + 1] & 0xC0 != 0x80 || bytes[i + 2] & 0xC0 != 0x80 {
                return Err(invalid("Malformed modified UTF-8"));
            }
            (
                (((b & 0x0F) as u16) << 12)
                    | (((bytes[i + 1] & 0x3F) as u16) << 6)
                    | (bytes[i + 2] & 0x3F) as u16,
                3,
            )
        } else {
            return Err(invalid("Malformed modified UTF-8"));
        };
        units.push(unit);
        i += adv;
    }
    // CESU-8 surrogate pairs combine into supplementary chars; lone surrogates
    // cannot live in a Rust String and are refused (Java readUTF would keep them).
    String::from_utf16(&units).map_err(|_| invalid("Malformed modified UTF-8"))
}

pub struct StorageWriter {
    buf: Vec<u8>,
}

impl StorageWriter {
    pub fn new() -> Self {
        StorageWriter { buf: Vec::new() }
    }

    pub fn utf(&mut self, s: &str) -> Result<(), StoreError> {
        let mut bytes = Vec::new();
        mutf8_encode(s, &mut bytes);
        if bytes.len() > u16::MAX as usize {
            return Err(invalid("UTF string exceeds 65535 bytes"));
        }
        self.buf.extend_from_slice(&(bytes.len() as u16).to_be_bytes());
        self.buf.extend_from_slice(&bytes);
        Ok(())
    }

    pub fn i32(&mut self, v: i32) {
        self.buf.extend_from_slice(&v.to_be_bytes());
    }

    pub fn i64(&mut self, v: i64) {
        self.buf.extend_from_slice(&v.to_be_bytes());
    }

    pub fn f64(&mut self, v: f64) {
        self.buf.extend_from_slice(&v.to_be_bytes());
    }

    pub fn boolean(&mut self, v: bool) {
        self.buf.push(v as u8);
    }

    /// Java writeChars: UTF-16BE code units, no length prefix.
    pub fn chars(&mut self, s: &str) {
        for unit in s.encode_utf16() {
            self.buf.extend_from_slice(&unit.to_be_bytes());
        }
    }

    pub fn finish(self) -> Vec<u8> {
        self.buf
    }
}

pub struct StorageReader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> StorageReader<'a> {
    pub fn new(bytes: &'a [u8]) -> Self {
        StorageReader { bytes, pos: 0 }
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8], StoreError> {
        if self.pos + n > self.bytes.len() {
            return Err(invalid("Unexpected end of store"));
        }
        let slice = &self.bytes[self.pos..self.pos + n];
        self.pos += n;
        Ok(slice)
    }

    pub fn utf(&mut self) -> Result<String, StoreError> {
        let len = u16::from_be_bytes(self.take(2)?.try_into().unwrap()) as usize;
        mutf8_decode(self.take(len)?)
    }

    pub fn i32(&mut self) -> Result<i32, StoreError> {
        Ok(i32::from_be_bytes(self.take(4)?.try_into().unwrap()))
    }

    pub fn i64(&mut self) -> Result<i64, StoreError> {
        Ok(i64::from_be_bytes(self.take(8)?.try_into().unwrap()))
    }

    pub fn f64(&mut self) -> Result<f64, StoreError> {
        Ok(f64::from_be_bytes(self.take(8)?.try_into().unwrap()))
    }

    pub fn boolean(&mut self) -> Result<bool, StoreError> {
        Ok(self.take(1)?[0] != 0)
    }

    fn char_unit(&mut self) -> Result<u16, StoreError> {
        Ok(u16::from_be_bytes(self.take(2)?.try_into().unwrap()))
    }

    /// Java readChar × n, assembled into a String (surrogate pairs combined).
    pub fn chars(&mut self, units: usize) -> Result<String, StoreError> {
        let mut buf = Vec::with_capacity(units);
        for _ in 0..units {
            buf.push(self.char_unit()?);
        }
        String::from_utf16(&buf).map_err(|_| invalid("Malformed UTF-16 template"))
    }

    /// CoreStorage: no trailing bytes allowed.
    pub fn finish(&self) -> Result<(), StoreError> {
        if self.pos != self.bytes.len() {
            return Err(invalid("Unexpected trailing store data"));
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// CoreStorage container: magic + payload, ≤2 MiB, recovery on failure
// ---------------------------------------------------------------------------

fn timestamp() -> u128 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos()
}

fn recovery_path(path: &str) -> String {
    format!("{}-recovery-{:x}.dat", path.trim_end_matches(".dat"), timestamp())
}

/// Missing file → Ok(None) (Kotlin: empty store). Any parse failure preserves
/// the original and best-effort writes a recovery copy.
fn load_store<T>(
    files: &dyn ConfigFiles,
    path: &str,
    magic: &str,
    parse: impl FnOnce(&mut StorageReader<'_>) -> Result<T, StoreError>,
) -> Result<Option<T>, StoreError> {
    let bytes = match files.read(&ConfigPath::new(path)?) {
        Ok(b) => b,
        Err(ConfigFileError::NotFound) => return Ok(None),
        Err(e) => return Err(e.into()),
    };
    let result = (|| {
        if bytes.len() > MAX_BYTES {
            return Err(invalid(format!("Store exceeds {MAX_BYTES} bytes")));
        }
        let mut r = StorageReader::new(&bytes);
        if r.utf()? != magic {
            return Err(invalid("Unknown store format"));
        }
        let value = parse(&mut r)?;
        r.finish()?;
        Ok(value)
    })();
    if result.is_err() {
        if let Ok(recovery) = ConfigPath::new(&recovery_path(path)) {
            let _ = files.write(&recovery, &bytes);
        }
    }
    result.map(Some)
}

fn write_store(files: &dyn ConfigFiles, path: &str, magic: &str, payload: &[u8]) -> Result<(), StoreError> {
    let mut w = StorageWriter::new();
    w.utf(magic)?;
    w.buf.extend_from_slice(payload);
    if w.buf.len() > MAX_BYTES {
        return Err(invalid(format!("Store exceeds {MAX_BYTES} bytes")));
    }
    // ConfigFiles::write replaces atomically (host-side temp+move equivalent).
    files.write(&ConfigPath::new(path)?, &w.buf)?;
    Ok(())
}

// ---------------------------------------------------------------------------
// Locations — core/LocationStore.kt, magic spotlight.locations.1
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq)]
pub struct SavedLocation {
    pub id: String,
    pub name: String,
    pub x: f64,
    pub y: f64,
    pub z: f64,
    pub dimension: String,
    pub scope: String,
}

fn validate_location(l: &SavedLocation) -> Result<(), StoreError> {
    text(&l.id, "Location ID", 128)?;
    text(&l.name, "Location name", 128)?;
    text(&l.dimension, "Dimension", 128)?;
    text(&l.scope, "Scope", 256)?;
    if !(l.x.is_finite() && l.y.is_finite() && l.z.is_finite()) {
        return Err(invalid("Coordinates must be finite"));
    }
    Ok(())
}

#[derive(Debug, Default)]
pub struct Locations {
    /// Keyed by (scope, id); duplicates refused on load.
    pub records: Vec<SavedLocation>,
}

impl Locations {
    pub fn load(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        let parsed = load_store(files, LOCATIONS_FILE, "spotlight.locations.1", |r| {
            let n = count(r.i32()?, MAX_LOCATIONS)?;
            let mut records: Vec<SavedLocation> = Vec::new();
            for _ in 0..n {
                let l = SavedLocation {
                    id: r.utf()?,
                    name: r.utf()?,
                    x: r.f64()?,
                    y: r.f64()?,
                    z: r.f64()?,
                    dimension: r.utf()?,
                    scope: r.utf()?,
                };
                validate_location(&l)?;
                if records.iter().any(|o| o.scope == l.scope && o.id == l.id) {
                    return Err(invalid(format!("Duplicate location: ({}, {})", l.scope, l.id)));
                }
                records.push(l);
            }
            Ok(records)
        })?;
        Ok(Locations { records: parsed.unwrap_or_default() })
    }

    pub fn save(&self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        if self.records.len() > MAX_LOCATIONS {
            return Err(invalid(format!("Too many locations (maximum {MAX_LOCATIONS})")));
        }
        let mut w = StorageWriter::new();
        w.i32(self.records.len() as i32);
        for l in &self.records {
            validate_location(l)?;
            w.utf(&l.id)?;
            w.utf(&l.name)?;
            w.f64(l.x);
            w.f64(l.y);
            w.f64(l.z);
            w.utf(&l.dimension)?;
            w.utf(&l.scope)?;
        }
        write_store(files, LOCATIONS_FILE, "spotlight.locations.1", &w.finish())
    }

    /// Sorted by (name, id), like Kotlin `list(scope)`.
    pub fn list(&self, scope: &str) -> Result<Vec<&SavedLocation>, StoreError> {
        text(scope, "Scope", 256)?;
        let mut out: Vec<&SavedLocation> = self.records.iter().filter(|l| l.scope == scope).collect();
        out.sort_by(|a, b| (&a.name, &a.id).cmp(&(&b.name, &b.id)));
        Ok(out)
    }

    pub fn put(&mut self, l: SavedLocation) -> Result<(), StoreError> {
        validate_location(&l)?;
        if !self.records.iter().any(|o| o.scope == l.scope && o.id == l.id)
            && self.records.len() >= MAX_LOCATIONS
        {
            return Err(invalid(format!("Too many locations (maximum {MAX_LOCATIONS})")));
        }
        match self.records.iter_mut().find(|o| o.scope == l.scope && o.id == l.id) {
            Some(slot) => *slot = l,
            None => self.records.push(l),
        }
        Ok(())
    }

    pub fn remove(&mut self, scope: &str, id: &str) -> Result<(), StoreError> {
        text(scope, "Scope", 256)?;
        text(id, "Location ID", 128)?;
        self.records.retain(|l| !(l.scope == scope && l.id == id));
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// Macros — core/Macros.kt MacroStore, magic spotlight.macros.1
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Macro {
    pub id: String,
    pub name: String,
    pub template: String,
}

fn validate_macro_id(id: &str) -> Result<(), StoreError> {
    text(id, "Macro ID", 128)?;
    if id == "." || id == ".." || id.contains('/') || id.contains('\\') {
        return Err(invalid("Macro ID must not be a path"));
    }
    Ok(())
}

fn validate_macro(m: &Macro) -> Result<(), StoreError> {
    validate_macro_id(&m.id)?;
    text(&m.name, "Macro name", 128)?;
    if utf16_len(&m.template) > MAX_TEMPLATE {
        return Err(invalid(format!("Macro template exceeds {MAX_TEMPLATE} characters")));
    }
    // validation lands with the MacroTemplates port (wave C/F). The length cap
    // still applies at this boundary; template bytes stay opaque (Kotlin allows
    // any chars, expansion re-validates the final command).
    Ok(())
}

#[derive(Debug, Default)]
pub struct Macros {
    pub records: Vec<Macro>,
}

impl Macros {
    pub fn load(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        let parsed = load_store(files, MACROS_FILE, "spotlight.macros.1", |r| {
            let n = count(r.i32()?, MAX_MACROS)?;
            let mut records: Vec<Macro> = Vec::new();
            for _ in 0..n {
                let id = r.utf()?;
                let name = r.utf()?;
                let units = count(r.i32()?, MAX_TEMPLATE)?;
                let template = r.chars(units)?;
                let m = Macro { id, name, template };
                validate_macro(&m)?;
                if records.iter().any(|o| o.id == m.id) {
                    return Err(invalid(format!("Duplicate macro ID: {}", m.id)));
                }
                records.push(m);
            }
            Ok(records)
        })?;
        Ok(Macros { records: parsed.unwrap_or_default() })
    }

    pub fn save(&self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        if self.records.len() > MAX_MACROS {
            return Err(invalid(format!("Too many macros (maximum {MAX_MACROS})")));
        }
        let mut w = StorageWriter::new();
        w.i32(self.records.len() as i32);
        for m in &self.records {
            validate_macro(m)?;
            w.utf(&m.id)?;
            w.utf(&m.name)?;
            w.i32(utf16_len(&m.template) as i32);
            w.chars(&m.template);
        }
        write_store(files, MACROS_FILE, "spotlight.macros.1", &w.finish())
    }

    /// Sorted by (name, id).
    pub fn list(&self) -> Vec<&Macro> {
        let mut out: Vec<&Macro> = self.records.iter().collect();
        out.sort_by(|a, b| (&a.name, &a.id).cmp(&(&b.name, &b.id)));
        out
    }

    pub fn put(&mut self, m: Macro) -> Result<(), StoreError> {
        validate_macro(&m)?;
        if !self.records.iter().any(|o| o.id == m.id) && self.records.len() >= MAX_MACROS {
            return Err(invalid(format!("Too many macros (maximum {MAX_MACROS})")));
        }
        match self.records.iter_mut().find(|o| o.id == m.id) {
            Some(slot) => *slot = m,
            None => self.records.push(m),
        }
        Ok(())
    }

    pub fn remove(&mut self, id: &str) -> Result<(), StoreError> {
        validate_macro_id(id)?;
        self.records.retain(|m| m.id != id);
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// Banners — platform/BannerStore.kt, magic spotlight.banners.1
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BannerLayer {
    /// BANNER_PATTERN registry id, stored raw (resolution needs a world; the
    /// editor wave resolves it). Kotlin text≤256.
    pub pattern: String,
    pub dye: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BannerDraft {
    pub base: String,
    pub layers: Vec<BannerLayer>,
}

impl Default for BannerDraft {
    fn default() -> Self {
        BannerDraft { base: "WHITE".into(), layers: Vec::new() }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BannerHistoryEntry {
    /// Dashed UUID, 36 chars (Kotlin UUID.fromString).
    pub id: String,
    pub draft: BannerDraft,
    pub shield: bool,
    pub timestamp_millis: i64,
}

fn validate_dye(name: &str) -> Result<(), StoreError> {
    text(name, "Dye color", 32)?;
    if !DYE_COLORS.contains(&name) {
        return Err(invalid(format!("Unknown dye color: {name}")));
    }
    Ok(())
}

fn read_draft(r: &mut StorageReader<'_>) -> Result<BannerDraft, StoreError> {
    let base = r.utf()?;
    validate_dye(&base)?;
    let n = count(r.i32()?, MAX_LAYERS)?;
    let mut layers = Vec::new();
    for _ in 0..n {
        let pattern = r.utf()?;
        text(&pattern, "Pattern ID", 256)?;
        let dye = r.utf()?;
        validate_dye(&dye)?;
        layers.push(BannerLayer { pattern, dye });
    }
    Ok(BannerDraft { base, layers })
}

fn write_draft(w: &mut StorageWriter, draft: &BannerDraft) -> Result<(), StoreError> {
    validate_dye(&draft.base)?;
    if draft.layers.len() > MAX_LAYERS {
        return Err(invalid(format!("Too many banner layers (maximum {MAX_LAYERS})")));
    }
    w.utf(&draft.base)?;
    w.i32(draft.layers.len() as i32);
    for layer in &draft.layers {
        text(&layer.pattern, "Pattern ID", 256)?;
        validate_dye(&layer.dye)?;
        w.utf(&layer.pattern)?;
        w.utf(&layer.dye)?;
    }
    Ok(())
}

#[derive(Debug, Default, Clone, PartialEq)]
pub struct Banners {
    pub draft: BannerDraft,
    pub history: Vec<BannerHistoryEntry>,
}

impl Banners {
    pub fn load(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        let parsed = load_store(files, BANNERS_FILE, "spotlight.banners.1", |r| {
            let draft = read_draft(r)?;
            let n = count(r.i32()?, MAX_HISTORY)?;
            let mut history = Vec::new();
            for _ in 0..n {
                let id = r.utf()?;
                text(&id, "History ID", 36)?;
                if !is_uuid(&id) {
                    return Err(invalid("History ID must be a dashed UUID"));
                }
                let draft = read_draft(r)?;
                let shield = r.boolean()?;
                let timestamp_millis = r.i64()?;
                history.push(BannerHistoryEntry { id, draft, shield, timestamp_millis });
            }
            Ok(Banners { draft, history })
        })?;
        Ok(parsed.unwrap_or_default())
    }

    pub fn save(&self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        if self.history.len() > MAX_HISTORY {
            return Err(invalid(format!("Too many history entries (maximum {MAX_HISTORY})")));
        }
        let mut w = StorageWriter::new();
        write_draft(&mut w, &self.draft)?;
        w.i32(self.history.len() as i32);
        for e in &self.history {
            text(&e.id, "History ID", 36)?;
            if !is_uuid(&e.id) {
                return Err(invalid("History ID must be a dashed UUID"));
            }
            w.utf(&e.id)?;
            write_draft(&mut w, &e.draft)?;
            w.boolean(e.shield);
            w.i64(e.timestamp_millis);
        }
        write_store(files, BANNERS_FILE, "spotlight.banners.1", &w.finish())
    }

    /// Kotlin addHistory: append then takeLast(50). Caller supplies id/timestamp
    /// (host millis + a UUID from the UI wave).
    pub fn push_history(&mut self, entry: BannerHistoryEntry) {
        self.history.push(entry);
        if self.history.len() > MAX_HISTORY {
            let excess = self.history.len() - MAX_HISTORY;
            self.history.drain(..excess);
        }
    }
}

// ---------------------------------------------------------------------------
// Vault / kits — deviation: CoreStorage container, id+count+components-string
// ---------------------------------------------------------------------------

/// No ItemStack codec on Horizon: `components` is opaque SNBT text preserved
/// verbatim (never parsed here); `id`/`count` are the only typed fields.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StackRef {
    pub id: String,
    pub count: i32,
    pub components: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SlottedStack {
    pub slot: u8,
    pub stack: StackRef,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VaultPage {
    pub number: u32,
    pub name: String,
    pub items: Vec<SlottedStack>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Kit {
    /// SHA-256 hex of the trimmed name (Kotlin ClientItemStorage.saveKit).
    pub id: String,
    pub name: String,
    pub version: i32,
    pub saved_slots: i32,
    pub items: Vec<SlottedStack>,
}

#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct Vault {
    pub revision: i64,
    pub pages_revision: i64,
    pub pages: Vec<VaultPage>,
    pub kits: Vec<Kit>,
    pub cursor: Option<StackRef>,
    pub cursor_source: Option<(u32, u8)>,
    pub local_inventory: Vec<SlottedStack>,
    /// Insertion order, oldest first. Identity includes opaque components.
    pub archive: Vec<StackRef>,
}

fn validate_stack(s: &StackRef) -> Result<(), StoreError> {
    text(&s.id, "Item ID", 256)?;
    if s.count <= 0 {
        return Err(invalid("Item count must be positive"));
    }
    // here (Kotlin validateStrict); the give path re-checks against host reads.
    if utf16_len(&s.components) > COMPONENTS_MAX {
        return Err(invalid(format!("Components string exceeds {COMPONENTS_MAX} characters")));
    }
    Ok(())
}

fn validate_items(items: &[SlottedStack], max_slot: u8) -> Result<(), StoreError> {
    let mut seen = [false; 256];
    for it in items {
        if it.slot >= max_slot {
            return Err(invalid(format!("Slot {} out of range 0..{}", it.slot, max_slot - 1)));
        }
        if seen[it.slot as usize] {
            return Err(invalid(format!("Duplicate slot {}", it.slot)));
        }
        seen[it.slot as usize] = true;
        validate_stack(&it.stack)?;
    }
    Ok(())
}

fn read_stack(r: &mut StorageReader<'_>) -> Result<StackRef, StoreError> {
    Ok(StackRef { id: r.utf()?, count: r.i32()?, components: r.utf()? })
}

fn write_stack(w: &mut StorageWriter, stack: &StackRef) -> Result<(), StoreError> {
    w.utf(&stack.id)?;
    w.i32(stack.count);
    w.utf(&stack.components)?;
    if w.buf.len() > VAULT_MAX_BYTES {
        return Err(invalid("Vault capacity exceeded; edit not saved"));
    }
    Ok(())
}

fn read_items(r: &mut StorageReader<'_>, max_slot: u8) -> Result<Vec<SlottedStack>, StoreError> {
    let n = count(r.i32()?, max_slot as usize)?;
    let mut items = Vec::new();
    for _ in 0..n {
        let slot_byte = r.i32()?;
        if !(0..=u8::MAX as i32).contains(&slot_byte) {
            return Err(invalid("Invalid slot"));
        }
        let stack = read_stack(r)?;
        items.push(SlottedStack { slot: slot_byte as u8, stack });
    }
    validate_items(&items, max_slot)?;
    Ok(items)
}

fn write_items(w: &mut StorageWriter, items: &[SlottedStack], max_slot: u8) -> Result<(), StoreError> {
    validate_items(items, max_slot)?;
    w.i32(items.len() as i32);
    for it in items {
        w.i32(it.slot as i32);
        write_stack(w, &it.stack)?;
    }
    Ok(())
}

// Only our exact filenames are candidates for restoration or eviction. Count
// everything (including exports, legacy NBT and unknown files) against the cap.
fn revision_number(name: &str) -> Option<i64> {
    let (number, suffix) = name.strip_prefix("revision-")?.strip_suffix(".dat")?.split_once('-')?;
    let n = number.parse::<i64>().ok()?;
    (n >= 0 && number == n.to_string() && suffix.len() == 32
        && suffix.bytes().all(|b| b.is_ascii_hexdigit())).then_some(n)
}

struct VaultFiles {
    usage: u64,
    revisions: Vec<(i64, String, u64)>,
}

impl VaultFiles {
    fn scan(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        let mut usage = 0u64;
        let mut revisions = Vec::new();
        let mut folders = vec![ConfigPath::new(VAULT_DIR)?];
        while let Some(folder) = folders.pop() {
            let mut after = None;
            loop {
                let entries = match files.list(&folder, after.as_deref(), 1024) {
                    Ok(entries) => entries,
                    Err(ConfigFileError::NotFound) if folder.as_str() == VAULT_DIR && after.is_none() => break,
                    Err(e) => return Err(e.into()),
                };
                if entries.is_empty() { break; }
                for entry in entries {
                    let name = entry.name;
                    match entry.stat.kind {
                        ConfigEntryKind::Folder => {
                            folders.push(ConfigPath::new(&format!("{}/{name}", folder.as_str()))?);
                        }
                        ConfigEntryKind::File => {
                            usage = usage.saturating_add(entry.stat.len);
                            if folder.as_str() == VAULT_DIR && let Some(n) = revision_number(&name) {
                                revisions.push((n, name.clone(), entry.stat.len));
                            }
                        }
                        _ => return Err(invalid("Unknown vault entry type")),
                    }
                    after = Some(name);
                }
            }
        }
        revisions.sort_unstable();
        Ok(Self { usage, revisions })
    }
}

impl Vault {
    pub fn load(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        let Some(bytes) = Self::current_bytes(files)? else { return Ok(Self::default()) };
        Self::decode(&bytes).inspect_err(|_| {
            // Repeated failures should not fill the data root with identical copies.
            if let Ok(backup) = ConfigPath::new("item-storage/vault-recovery.dat")
                && bytes.len() <= VAULT_MAX_BYTES && matches!(files.stat(&backup), Ok(None))
                && VaultFiles::scan(files).is_ok_and(|scan| scan.usage <= VAULT_DISK_CAP - bytes.len() as u64)
            {
                let _ = files.write(&backup, &bytes);
            }
        })
    }

    fn current_bytes(files: &dyn ConfigFiles) -> Result<Option<Vec<u8>>, StoreError> {
        match Self::read_bytes(files, &ConfigPath::new(VAULT_FILE)?) {
            Ok(bytes) => Ok(Some(bytes)),
            Err(StoreError::Io(ConfigFileError::NotFound)) => Ok(None),
            Err(e) => Err(e),
        }
    }

    fn read_bytes(files: &dyn ConfigFiles, path: &ConfigPath) -> Result<Vec<u8>, StoreError> {
        if files.stat(path)?.is_some_and(|stat| stat.len > VAULT_MAX_BYTES as u64) {
            return Err(invalid("Vault exceeds 16 MiB"));
        }
        Ok(files.read(path)?)
    }

    fn decode(bytes: &[u8]) -> Result<Self, StoreError> {
        if bytes.len() > VAULT_MAX_BYTES {
            return Err(invalid("Vault exceeds 16 MiB"));
        }
        let r = &mut StorageReader::new(bytes);
        let version = match (r.utf()?.as_str(), r.i32()?) {
            ("spotlight.vault.1", 1) => 1,
            ("spotlight.vault.2", 2) => 2,
            _ => return Err(invalid("Unsupported vault version; original preserved")),
        };
        let revision = r.i64()?;
        if revision < 0 { return Err(invalid("Invalid vault revision")); }
        let pages = {
            let np = count(r.i32()?, MAX_PAGES)?;
            let mut pages = Vec::new();
            for _ in 0..np {
                let number = r.i32()?;
                if number <= 0 {
                    return Err(invalid("Page must be 1..2147483647"));
                }
                let name = r.utf()?;
                text(&name, "Page name", 128)?;
                let items = read_items(r, PAGE_SLOTS)?;
                if pages.iter().any(|p: &VaultPage| p.number == number as u32) {
                    return Err(invalid(format!("Duplicate page {number}")));
                }
                pages.push(VaultPage { number: number as u32, name, items });
            }
            pages
        };
        let kits = {
            let nk = count(r.i32()?, MAX_KITS)?;
            let mut kits = Vec::new();
            for _ in 0..nk {
                let id = r.utf()?;
                text(&id, "Kit ID", 128)?;
                let name = r.utf()?;
                text(&name, "Kit name", 128)?;
                let version = r.i32()?;
                let saved_slots = r.i32()?;
                // Full kits save 41 slots; legacy saves 36 + explicit extras.
                if version != 1 || !(36..=KIT_SLOTS as i32).contains(&saved_slots) {
                    return Err(invalid("Unsupported kit version/slots"));
                }
                let items = read_items(r, KIT_SLOTS)?;
                if kits.iter().any(|k: &Kit| k.id == id) {
                    return Err(invalid(format!("Duplicate kit ID: {id}")));
                }
                kits.push(Kit { id, name, version, saved_slots, items });
            }
            kits
        };
        let mut vault = Self { revision, pages, kits, ..Self::default() };
        if version == 2 {
            vault.pages_revision = r.i64()?;
            if !(0..=revision).contains(&vault.pages_revision) {
                return Err(invalid("Invalid pages revision"));
            }
            match r.i32()? {
                0 => (),
                kind @ (1 | 2) => {
                    vault.cursor = Some(read_stack(r)?);
                    if kind == 2 {
                        vault.cursor_source = Some((r.i32()? as u32, r.take(1)?[0]));
                    }
                }
                _ => return Err(invalid("Invalid cursor")),
            }
            vault.local_inventory = read_items(r, 36)?;
            for _ in 0..count(r.i32()?, MAX_ARCHIVE)? {
                vault.archive.push(read_stack(r)?);
            }
            vault.validate_extras()?;
        }
        r.finish()?;
        Ok(vault)
    }

    fn validate_extras(&self) -> Result<(), StoreError> {
        if let Some(stack) = &self.cursor { validate_stack(stack)?; }
        if let Some((page, slot)) = self.cursor_source
            && (self.cursor.is_none() || !(1..=i32::MAX as u32).contains(&page) || slot >= PAGE_SLOTS)
        {
            return Err(invalid("Invalid cursor source"));
        }
        if self.archive.len() > MAX_ARCHIVE { return Err(invalid("Too many archive entries")); }
        for stack in &self.archive { validate_stack(stack)?; }
        Ok(())
    }

    fn encode(&self, revision: i64, pages_revision: i64) -> Result<Vec<u8>, StoreError> {
        if self.pages.len() > MAX_PAGES {
            return Err(invalid(format!("Too many pages (maximum {MAX_PAGES})")));
        }
        if self.kits.len() > MAX_KITS {
            return Err(invalid(format!("Too many kits (maximum {MAX_KITS})")));
        }
        let mut w = StorageWriter::new();
        w.utf("spotlight.vault.2")?;
        w.i32(2);
        w.i64(revision);
        w.i32(self.pages.len() as i32);
        let mut page_numbers = std::collections::BTreeSet::new();
        for p in &self.pages {
            if p.number == 0 || p.number > i32::MAX as u32 || !page_numbers.insert(p.number) {
                return Err(invalid("Page must be 1..2147483647"));
            }
            text(&p.name, "Page name", 128)?;
            w.i32(p.number as i32);
            w.utf(&p.name)?;
            write_items(&mut w, &p.items, PAGE_SLOTS)?;
        }
        w.i32(self.kits.len() as i32);
        let mut kit_ids = std::collections::BTreeSet::new();
        for k in &self.kits {
            if !kit_ids.insert(&k.id) || k.version != 1 || !(36..=KIT_SLOTS as i32).contains(&k.saved_slots) {
                return Err(invalid("Duplicate kit ID or unsupported kit version/slots"));
            }
            text(&k.id, "Kit ID", 128)?;
            text(&k.name, "Kit name", 128)?;
            w.utf(&k.id)?;
            w.utf(&k.name)?;
            w.i32(k.version);
            w.i32(k.saved_slots);
            write_items(&mut w, &k.items, KIT_SLOTS)?;
        }
        self.validate_extras()?;
        w.i64(pages_revision);
        w.i32(if self.cursor_source.is_some() { 2 } else { i32::from(self.cursor.is_some()) });
        if let Some(stack) = &self.cursor { write_stack(&mut w, stack)?; }
        if let Some((page, slot)) = self.cursor_source {
            w.i32(page as i32);
            w.buf.push(slot);
        }
        write_items(&mut w, &self.local_inventory, 36)?;
        w.i32(self.archive.len() as i32);
        for stack in &self.archive { write_stack(&mut w, stack)?; }
        let bytes = w.finish();
        if bytes.len() > VAULT_MAX_BYTES {
            return Err(invalid("Vault capacity exceeded; edit not saved"));
        }
        Ok(bytes)
    }

    /// Local revision filenames, oldest first. Never interpret NBT as a Rust store.
    pub fn history(files: &dyn ConfigFiles) -> Result<Vec<String>, StoreError> {
        Ok(VaultFiles::scan(files)?.revisions.into_iter().map(|(_, name, _)| name).collect())
    }

    /// Also usable for read-only recovery when current is corrupt.
    pub fn read_revision(files: &dyn ConfigFiles, name: &str) -> Result<Self, StoreError> {
        let n = revision_number(name).ok_or_else(|| invalid("Unknown vault revision"))?;
        let path = ConfigPath::new(&format!("{VAULT_DIR}/{name}"))?;
        let vault = Self::decode(&Self::read_bytes(files, &path)?)?;
        if vault.revision != n { return Err(invalid("Vault revision mismatch")); }
        Ok(vault)
    }

    /// Restore as a new commit, never roll the revision counters back.
    pub fn restore_revision(&mut self, files: &dyn ConfigFiles, name: &str) -> Result<(), StoreError> {
        if self.cursor.is_some() { return Err(invalid("Place saved local cursor before restoring revisions")); }
        let mut draft = Self::read_revision(files, name)?;
        draft.revision = self.revision;
        draft.pages_revision = self.pages_revision;
        draft.commit(files, VAULT_DISK_CAP, true)?;
        *self = draft;
        Ok(())
    }

    /// Discard the entire draft on either validation or persistence failure.
    pub fn mutate<T>(&mut self, files: &dyn ConfigFiles, edit: impl FnOnce(&mut Self) -> Result<T, StoreError>) -> Result<T, StoreError> {
        let mut draft = self.clone();
        let result = edit(&mut draft)?;
        if draft.revision != self.revision || draft.pages_revision != self.pages_revision {
            return Err(invalid("Cannot edit vault revisions"));
        }
        if draft != *self {
            draft.save(files)?;
            *self = draft;
        }
        Ok(result)
    }

    pub fn save(&mut self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        self.commit(files, VAULT_DISK_CAP, false)
    }

    fn commit(&mut self, files: &dyn ConfigFiles, cap: u64, restoring: bool) -> Result<(), StoreError> {
        let path = ConfigPath::new(VAULT_FILE)?;
        let original = Self::current_bytes(files)?;
        let current = original.as_deref().map(Self::decode).transpose()?.unwrap_or_default();
        if current.revision != self.revision || current.pages_revision != self.pages_revision {
            return Err(invalid("Storage changed; reload before saving"));
        }
        if restoring && current.cursor.is_some() {
            return Err(invalid("Place saved local cursor before restoring revisions"));
        }
        if original.is_some() && current == *self { return Ok(()); }

        let VaultFiles { usage, revisions } = VaultFiles::scan(files)?;
        let mut base = current.revision;
        let mut pages_revision = current.pages_revision;
        if original.is_none() && let Some((n, _, _)) = revisions.last() {
            if !restoring { return Err(invalid("Missing current vault; restore a revision first")); }
            base = *n;
            pages_revision = base;
        }
        let next = base.checked_add(1).ok_or_else(|| invalid("Vault revision overflow"))?;
        if self.pages != current.pages {
            pages_revision = pages_revision.checked_add(1).ok_or_else(|| invalid("Pages revision overflow"))?;
        }
        let bytes = self.encode(next, pages_revision)?;
        // A pre-history v1 file has no recovery copy yet. Preserve its exact bytes.
        let mut backup = original.as_deref();
        if let Some(data) = backup {
            for (n, name, _) in &revisions {
                if *n < base { continue; }
                let snapshot = ConfigPath::new(&format!("{VAULT_DIR}/{name}"))?;
                if *n > base || Self::read_bytes(files, &snapshot)? != data {
                    return Err(invalid("Conflicting vault history; original preserved"));
                }
                backup = None;
            }
        }
        let mut projected = usage.saturating_add(2 * bytes.len() as u64)
            .saturating_add(backup.map_or(0, |b| b.len() as u64));
        let mut evict = Vec::new();
        let eligible = revisions.partition_point(|(n, _, _)| *n <= base);
        let keep = VAULT_HISTORY - 1 - usize::from(backup.is_some());
        // Reserve both publication and atomic replacement. Keep the newest
        // recovery file and never recycle malformed or future snapshots.
        for (n, name, len) in &revisions[..eligible.saturating_sub(1)] {
            if projected <= cap && eligible - evict.len() <= keep { break; }
            if *n >= base || *len > VAULT_MAX_BYTES as u64 || Self::read_revision(files, name).is_err() { continue; }
            projected = projected.saturating_sub(*len);
            evict.push(ConfigPath::new(&format!("{VAULT_DIR}/{name}"))?);
        }
        if projected > cap { return Err(invalid("Vault disk cap reached; edit not saved")); }

        let publish = |n, data: &[u8]| -> Result<ConfigPath, StoreError> {
            let name = format!("{VAULT_DIR}/revision-{n}-{:032x}.dat", timestamp());
            let revision = ConfigPath::new(&name)?;
            if files.stat(&revision)?.is_some() { return Err(invalid("Vault revision already exists")); }
            files.write(&revision, data)?;
            Ok(revision)
        };
        let previous = backup.map(|data| publish(base, data)).transpose()?;
        let result = publish(next, &bytes).and_then(|revision| {
            files.write(&path, &bytes).inspect_err(|_| { let _ = files.delete(&revision); })?;
            Ok(())
        });
        if let Err(error) = result {
            if let Some(previous) = previous { let _ = files.delete(&previous); }
            return Err(error);
        }
        self.revision = next;
        self.pages_revision = pages_revision;
        // Cleanup cannot turn a successful current write into a reported failure.
        for old in evict { let _ = files.delete(&old); }
        Ok(())
    }

    /// Kotlin saveKit: trimmed name 1..128, id = SHA-256 hex, duplicate name
    /// refused, slots 0..40. Returns the kit id (`kit:<id>` palette entries).
    pub fn save_kit(&mut self, name: &str, items: Vec<SlottedStack>) -> Result<String, StoreError> {
        let name = name.trim();
        text(name, "Kit name", 128)?;
        if self.kits.iter().any(|k| k.name == name) {
            return Err(invalid(format!("Kit already exists: {name}")));
        }
        validate_items(&items, KIT_SLOTS)?;
        if self.kits.len() >= MAX_KITS {
            return Err(invalid(format!("Too many kits (maximum {MAX_KITS})")));
        }
        let id = sha256_hex(name.as_bytes());
        self.kits.push(Kit {
            id: id.clone(),
            name: name.to_string(),
            version: 1,
            saved_slots: KIT_SLOTS as i32,
            items,
        });
        Ok(id)
    }

    pub fn delete_kit(&mut self, id: &str) -> bool {
        let before = self.kits.len();
        self.kits.retain(|k| k.id != id);
        self.kits.len() != before
    }

    /// Default page container, like Kotlin `page(n)`.
    pub fn page(&self, number: u32) -> VaultPage {
        self.pages
            .iter()
            .find(|p| p.number == number)
            .cloned()
            .unwrap_or(VaultPage { number, name: format!("Page {number}"), items: Vec::new() })
    }
}

// ---------------------------------------------------------------------------
// Java Properties subset (settings / music / preferences files)
// ---------------------------------------------------------------------------

/// Minimal java.util.Properties reader: `key=value` / `key:value` / whitespace
/// separator, `#`/`!` comments, backslash continuations, `\t \n \r \f \\ \" \'
/// \space \uXXXX` escapes. Later duplicate keys win. Malformed `\u` → Err.
pub(crate) fn parse_properties(text: &str) -> Result<Vec<(String, String)>, StoreError> {
    properties(text, false)
}

fn properties(text: &str, editing: bool) -> Result<Vec<(String, String)>, StoreError> {
    let mut map: BTreeMap<String, String> = BTreeMap::new();
    let normalized;
    let text = if text.contains('\r') {
        normalized = text.replace("\r\n", "\n").replace('\r', "\n");
        &normalized
    } else { text };
    let mut lines = text.lines();
    while let Some(raw) = lines.next() {
        let line = raw.trim_start_matches([' ', '\t', '\u{000C}']);
        if line.is_empty() || line.starts_with('#') || line.starts_with('!') {
            continue;
        }
        let mut logical = line.to_string();
        while logical.bytes().rev().take_while(|&b| b == b'\\').count() % 2 == 1 {
            logical.pop();
            match lines.next() {
                Some(next) => logical.push_str(next.trim_start_matches([' ', '\t', '\u{000C}'])),
                None if editing => return Err(invalid("Incomplete properties continuation")),
                None => break,
            }
        }
        // First unescaped '=', ':' or whitespace separates key from value.
        let mut key_raw = String::new();
        let mut value_raw = String::new();
        let mut escaped = false;
        let mut in_value = false;
        let mut skip_sep = false;
        for c in logical.chars() {
            if in_value {
                // Java Properties: after a whitespace separator, skip further
                // whitespace and one optional '=' or ':' before the value.
                if skip_sep {
                    if c == ' ' || c == '\t' || c == '\u{000C}' {
                        continue;
                    }
                    skip_sep = false;
                    if c == '=' || c == ':' {
                        continue;
                    }
                }
                value_raw.push(c);
                continue;
            }
            if escaped {
                key_raw.push('\\');
                key_raw.push(c);
                escaped = false;
                continue;
            }
            match c {
                '\\' => escaped = true,
                '=' | ':' => in_value = true,
                ' ' | '\t' | '\u{000C}' => {
                    in_value = true;
                    skip_sep = true;
                }
                _ => key_raw.push(c),
            }
        }
        if escaped {
            key_raw.push('\\');
        }
        let value_raw = value_raw.trim_start_matches([' ', '\t', '\u{000C}']).to_string();
        let key = unescape(&key_raw)?;
        let value = unescape(&value_raw)?;
        if key.is_empty() {
            return Err(invalid("Malformed properties: empty key"));
        }
        if editing && map.get(&key).is_some_and(|previous| previous != &value) {
            return Err(invalid("Conflicting property values; original preserved"));
        }
        map.insert(key, value);
    }
    Ok(map.into_iter().collect())
}

fn unescape(s: &str) -> Result<String, StoreError> {
    let mut units: Vec<u16> = Vec::new();
    let mut chars = s.chars();
    while let Some(c) = chars.next() {
        if c != '\\' {
            units.extend(c.encode_utf16(&mut [0; 2]).iter().copied());
            continue;
        }
        match chars.next() {
            Some('t') => units.push('\t' as u16),
            Some('n') => units.push('\n' as u16),
            Some('r') => units.push('\r' as u16),
            Some('f') => units.push(0x0C),
            Some('u') => {
                let mut hex = String::new();
                for _ in 0..4 {
                    hex.push(chars.next().filter(char::is_ascii_hexdigit)
                        .ok_or_else(|| invalid("Malformed \\u escape"))?);
                }
                let unit = u16::from_str_radix(&hex, 16)
                    .map_err(|_| invalid("Malformed \\u escape"))?;
                units.push(unit);
            }
            Some(other) => units.extend(other.encode_utf16(&mut [0; 2]).iter().copied()),
            None => {}
        }
    }
    String::from_utf16(&units).map_err(|_| invalid("Malformed properties escape"))
}

/// Java Properties.store-compatible writer: `# comment` header, escaped keys and
/// values, non-ASCII as `\uXXXX` (so the file is pure ASCII and reads back under
/// both ISO-8859-1 and UTF-8, like Kotlin's).
pub(crate) fn write_properties(entries: &[(String, String)], comment: &str) -> String {
    fn escape(s: &str, is_key: bool) -> String {
        let mut out = String::new();
        for (i, c) in s.chars().enumerate() {
            match c {
                '\\' => out.push_str("\\\\"),
                '\t' => out.push_str("\\t"),
                '\n' => out.push_str("\\n"),
                '\r' => out.push_str("\\r"),
                '\u{000C}' => out.push_str("\\f"),
                ' ' if is_key || i == 0 => out.push_str("\\ "),
                '=' | ':' | '#' | '!' => {
                    out.push('\\');
                    out.push(c);
                }
                c if (c as u32) < 0x20 || (c as u32) > 0x7E => {
                    let mut buf = [0u16; 2];
                    for unit in c.encode_utf16(&mut buf) {
                        out.push_str(&format!("\\u{unit:04x}"));
                    }
                }
                c => out.push(c),
            }
        }
        out
    }
    let mut out = format!("# {comment}\n");
    for (k, v) in entries {
        out.push_str(&escape(k, true));
        out.push('=');
        out.push_str(&escape(v, false));
        out.push('\n');
    }
    out
}

/// java.util.Properties.load(InputStream) reads ISO-8859-1; Kotlin writes ASCII
/// with \uXXXX escapes, so this matches byte-for-byte for our files.
fn latin1(bytes: &[u8]) -> String {
    bytes.iter().map(|&b| b as char).collect()
}

fn read_properties(files: &dyn ConfigFiles, path: &str, editing: bool) -> Result<Vec<(String, String)>, StoreError> {
    let bytes = match files.read(&ConfigPath::new(path)?) {
        Ok(b) => b,
        Err(ConfigFileError::NotFound) => return Ok(Vec::new()),
        Err(e) => return Err(e.into()),
    };
    if path == SETTINGS_FILE && bytes.len() as u64 > SETTINGS_MAX_BYTES {
        return Err(invalid("Settings file too large"));
    }
    properties(&latin1(&bytes), editing)
}

fn write_properties_file(
    files: &dyn ConfigFiles,
    path: &str,
    entries: &[(String, String)],
    comment: &str,
) -> Result<(), StoreError> {
    let text = write_properties(entries, comment);
    files.write(&ConfigPath::new(path)?, text.as_bytes())?;
    Ok(())
}

fn strict_bool(value: &str, key: &str) -> Result<bool, StoreError> {
    match value {
        "true" => Ok(true),
        "false" => Ok(false),
        _ => Err(invalid(format!("{key} must be true or false"))),
    }
}

fn lookup<'a>(entries: &'a [(String, String)], key: &str) -> Option<&'a str> {
    entries.iter().find(|(k, _)| k == key).map(|(_, v)| v.as_str())
}

// Java commands.1/commands.2: aliases must survive hotkey-only editing.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct CommandBinding {
    pub alias: String,
    pub chord: String,
    pub options: crate::settings::hotkeys::HotkeySettings,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct CommandSettings {
    bindings: std::collections::BTreeMap<String, CommandBinding>,
    pub hotkey_revision: u64,
}

fn normalize_alias(value: &str) -> Result<String, StoreError> {
    if utf16_len(value) > 64 { return Err(invalid("Alias too long (maximum 64)")); }
    let value = value.trim().to_lowercase();
    if !value.is_empty() && (!value.bytes().next().is_some_and(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
        || !value.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_.-".contains(&b))) {
        return Err(invalid("Alias must be one ASCII command token"));
    }
    Ok(value)
}

impl CommandSettings {
    pub fn load(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        let bytes = match files.read(&ConfigPath::new(COMMANDS_FILE)?) {
            Ok(bytes) => bytes,
            Err(ConfigFileError::NotFound) => return Ok(Self::default()),
            Err(e) => return Err(e.into()),
        };
        let result = (|| {
            if bytes.len() > MAX_BYTES { return Err(invalid("Command store too large")); }
            let mut reader = StorageReader::new(&bytes);
            let with_options = match reader.utf()?.as_str() {
                "spotlight.commands.1" => false, "spotlight.commands.2" => true,
                _ => return Err(invalid("Unknown store format")),
            };
            let records = count(reader.i32()?, 1024)?;
            let mut out = Self::default();
            let mut aliases = std::collections::BTreeSet::new();
            let mut chords = std::collections::BTreeSet::new();
            for _ in 0..records {
                let id = reader.utf()?;
                text(&id, "Command ID", 128)?;
                let alias = normalize_alias(&reader.utf()?)?;
                let chord = crate::settings::hotkeys::normalize_chord(&reader.utf()?)?;
                let options = if with_options {
                    let bytes = reader.take(3)?;
                    crate::settings::hotkeys::HotkeySettings::from_encoded(bytes[0], bytes[1], bytes[2])?
                } else { Default::default() };
                if out.bindings.contains_key(&id) { return Err(invalid("Duplicate command ID")); }
                if alias.is_empty() && chord.is_empty() { return Err(invalid("Empty command binding")); }
                if !alias.is_empty() && !aliases.insert(alias.clone()) { return Err(invalid("Duplicate alias")); }
                if !chord.is_empty() && !chords.insert(chord.clone()) { return Err(invalid("Duplicate hotkey")); }
                let options = if chord.is_empty() { Default::default() } else { options };
                out.bindings.insert(id, CommandBinding { alias, chord, options });
            }
            reader.finish()?;
            Ok(out)
        })();
        if result.is_err() {
            if let Ok(path) = ConfigPath::new(&recovery_path(COMMANDS_FILE)) { let _ = files.write(&path, &bytes); }
        }
        result
    }

    pub fn bindings(&self) -> impl Iterator<Item = (&str, &CommandBinding)> {
        self.bindings.iter().map(|(id, binding)| (id.as_str(), binding))
    }

    pub fn binding(&self, id: &str) -> Option<&CommandBinding> { self.bindings.get(id) }

    pub fn resolve_alias(&self, value: &str) -> Option<&str> {
        let value = value.trim().to_lowercase();
        self.bindings().find(|(_, b)| !b.alias.is_empty() && b.alias == value).map(|(id, _)| id)
    }

    pub fn set_hotkey(&mut self, files: &dyn ConfigFiles, id: &str, chord: &str,
        options: crate::settings::hotkeys::HotkeySettings) -> Result<(), StoreError> {
        text(id, "Command ID", 128)?;
        let chord = crate::settings::hotkeys::normalize_chord(chord)?;
        if !chord.is_empty() && self.bindings().any(|(other, b)| other != id && b.chord == chord) {
            return Err(invalid(format!("Hotkey already assigned: {chord}")));
        }
        let mut next = self.clone();
        let binding = next.bindings.entry(id.into()).or_default();
        binding.chord = chord;
        binding.options = if binding.chord.is_empty() { Default::default() } else { options };
        next.persist_binding(files, id)?;
        next.hotkey_revision = self.hotkey_revision.wrapping_add(1);
        *self = next;
        Ok(())
    }

    pub fn set_alias(&mut self, files: &dyn ConfigFiles, id: &str, alias: &str) -> Result<(), StoreError> {
        text(id, "Command ID", 128)?;
        let alias = normalize_alias(alias)?;
        if !alias.is_empty() && self.bindings().any(|(other, b)| other != id && b.alias == alias) {
            return Err(invalid(format!("Alias already assigned: {alias}")));
        }
        let mut next = self.clone();
        next.bindings.entry(id.into()).or_default().alias = alias;
        next.persist_binding(files, id)?;
        *self = next;
        Ok(())
    }

    fn persist_binding(&mut self, files: &dyn ConfigFiles, id: &str) -> Result<(), StoreError> {
        if self.bindings.get(id).is_some_and(|b| b.alias.is_empty() && b.chord.is_empty()) { self.bindings.remove(id); }
        if self.bindings.len() > 1024 { return Err(invalid("Too many command bindings (maximum 1024)")); }
        let custom = self.bindings.values().any(|b| b.options != Default::default());
        let mut writer = StorageWriter::new();
        writer.i32(self.bindings.len() as i32);
        for (id, binding) in &self.bindings {
            writer.utf(id)?;
            writer.utf(&binding.alias)?;
            writer.utf(&binding.chord)?;
            if custom { writer.buf.extend_from_slice(&binding.options.encoded()); }
        }
        write_store(files, COMMANDS_FILE, if custom { "spotlight.commands.2" } else { "spotlight.commands.1" }, &writer.finish())
    }
}

// ---------------------------------------------------------------------------
// SpotlightSettings — core/SpotlightSettings.kt (spotlight/settings.properties)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SpotlightSettings {
    pub replace_command_key: bool,
    pub animations: bool,
    pub grid_mode: bool,
    pub auto_run_argument_free_macros: bool,
    pub retain_clipboard_history: bool,
    pub recommendations: bool,
}

impl Default for SpotlightSettings {
    fn default() -> Self {
        SpotlightSettings { replace_command_key: false, animations: true, grid_mode: false, auto_run_argument_free_macros: false, retain_clipboard_history: false, recommendations: true }
    }
}

impl SpotlightSettings {
    /// File cap 65536 bytes; strict booleans; missing file → defaults.

    pub fn load(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        let entries = settings_entries(files, false)?;
        let mut out = Self::default();
        for (key, value) in entries {
            let enabled = value == "true";
            match key.as_str() {
                "replaceCommandKey" => out.replace_command_key = enabled,
                "animations" => out.animations = enabled,
                "gridMode" => out.grid_mode = enabled,
                "autoRunArgumentFreeMacros" => out.auto_run_argument_free_macros = enabled,
                "retainClipboardHistory" => out.retain_clipboard_history = enabled,
                "recommendations" => out.recommendations = enabled,
                _ => (),
            }
        }
        Ok(out)
    }

    pub fn save(&self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        let mut entries = settings_entries(files, true)?;
        for (key, value) in [
            ("replaceCommandKey", self.replace_command_key),
            ("animations", self.animations),
            ("gridMode", self.grid_mode),
            ("autoRunArgumentFreeMacros", self.auto_run_argument_free_macros),
            ("retainClipboardHistory", self.retain_clipboard_history),
            ("recommendations", self.recommendations),
        ] {
            entries.retain(|(k, _)| k != key);
            entries.push((key.into(), value.to_string()));
        }
        write_settings_entries(files, &entries)
    }
}

/// Additional Java settings, separate to preserve existing SpotlightSettings literals.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SpotlightOptions {
    pub close_on_open_key: bool,
    pub retain_chat_history: bool,
    pub side_preview: bool,
    pub palette_size: u16,
    pub animation_speed: u16,
}

impl Default for SpotlightOptions {
    fn default() -> Self {
        Self { close_on_open_key: true, retain_chat_history: false, side_preview: false,
            palette_size: 100, animation_speed: 100 }
    }
}

impl SpotlightOptions {
    pub fn load(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        let entries = settings_entries(files, false)?;

        // Java accepts malformed/out-of-range percentages by falling back to 100.
        let percent = |key| lookup(&entries, key).and_then(setting_percent).unwrap_or(100);
        Ok(Self {
            close_on_open_key: lookup(&entries, "closeOnOpenKey") != Some("false"),
            retain_chat_history: lookup(&entries, "retainChatHistory") == Some("true"),
            side_preview: lookup(&entries, "sidePreview") == Some("true"),
            palette_size: percent("paletteSize"), animation_speed: percent("animationSpeed"),
        })
    }

    pub fn save(&self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        if !(50..=200).contains(&self.palette_size) || !(50..=200).contains(&self.animation_speed) {
            return Err(invalid("Setting percentage must be in 50..200"));
        }
        let mut entries = settings_entries(files, true)?;
        for (key, value) in [
            ("closeOnOpenKey", self.close_on_open_key.to_string()),
            ("retainChatHistory", self.retain_chat_history.to_string()),
            ("sidePreview", self.side_preview.to_string()),
        ] {
            entries.retain(|(k, _)| k != key);
            entries.push((key.into(), value));
        }
        for (key, value) in [("paletteSize", self.palette_size), ("animationSpeed", self.animation_speed)] {
            // An unrelated toggle must not replace an unrecognized percentage with its fallback.
            if value == 100 && lookup(&entries, key).is_some_and(|s| setting_percent(s).is_none()) { continue; }
            entries.retain(|(k, _)| k != key);
            entries.push((key.into(), value.to_string()));
        }
        write_settings_entries(files, &entries)
    }
}

fn setting_percent(value: &str) -> Option<u16> {
    value.parse().ok().filter(|v| (50..=200).contains(v))
}

fn settings_entries(files: &dyn ConfigFiles, editing: bool) -> Result<Vec<(String, String)>, StoreError> {
    let entries = read_properties(files, SETTINGS_FILE, editing)?;
    // Kotlin loads both groups as one file; never repair a failed load by
    // saving defaults over a malformed value in either group.
    for (key, value) in &entries {
        match key.as_str() {
            "replaceCommandKey" | "animations" | "gridMode" | "autoRunArgumentFreeMacros"
            | "retainClipboardHistory" | "recommendations" | "closeOnOpenKey"
            | "retainChatHistory" | "sidePreview" => { strict_bool(value, key)?; }
            _ => (),
        }
    }
    Ok(entries)
}

fn write_settings_entries(files: &dyn ConfigFiles, entries: &[(String, String)]) -> Result<(), StoreError> {
    let bytes = write_properties(entries, "Spotlight settings");
    if bytes.len() as u64 > SETTINGS_MAX_BYTES { return Err(invalid("Settings file too large")); }
    files.write(&ConfigPath::new(SETTINGS_FILE)?, bytes.as_bytes())?;
    Ok(())
}

// ---------------------------------------------------------------------------
// MusicPreferences — core/MusicPreferences.kt (spotlight/music.properties)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct MusicPrefs {
    pub endless: bool,
}

impl MusicPrefs {
    /// Errors are surfaced, non-fatal (Kotlin keeps `error` and the default).
    pub fn load(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        let entries = read_properties(files, MUSIC_FILE, false)?;
        let value = lookup(&entries, "endless").unwrap_or("false");
        Ok(MusicPrefs { endless: strict_bool(value, "endless")? })
    }

    pub fn save(&self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        let mut entries = read_properties(files, MUSIC_FILE, true)?;
        if let Some(value) = lookup(&entries, "endless") { strict_bool(value, "endless")?; }
        entries.retain(|(key, _)| key != "endless");
        entries.push(("endless".into(), self.endless.to_string()));
        write_properties_file(files, MUSIC_FILE, &entries, "Spotlight music")
    }
}

// ---------------------------------------------------------------------------
// Preferences — core/Core.kt:180-243 (spotlight.properties, favorites/recent)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Preferences {
    /// Insertion order, FIFO eviction at 128.
    pub favorites: Vec<String>,
    /// MRU order (front = newest), capped at 60.
    pub recent: Vec<String>,
}

impl Preferences {
    pub fn load(files: &dyn ConfigFiles) -> Result<Self, StoreError> {
        Self::from_entries(&read_properties(files, PREFS_FILE, false)?)
    }

    fn from_entries(entries: &[(String, String)]) -> Result<Self, StoreError> {
        fn read(entries: &[(String, String)], prefix: &str, limit: usize) -> Result<Vec<String>, StoreError> {
            let raw = lookup(entries, &format!("{prefix}.count")).unwrap_or("0");
            let n: i32 = raw
                .trim()
                .parse()
                .map_err(|_| invalid(format!("Invalid {prefix} count")))?;
            if n < 0 {
                return Err(invalid(format!("Invalid {prefix} count")));
            }
            let mut out: Vec<String> = Vec::new();
            for i in 0..(n as usize).min(limit) {
                let value = lookup(entries, &format!("{prefix}.{i}"))
                    .ok_or_else(|| invalid(format!("Missing {prefix}.{i}")))?;
                if value.is_empty() || value.chars().all(char::is_whitespace) {
                    return Err(invalid("Blank preference ID"));
                }
                if !out.iter().any(|o| o == value) {
                    out.push(value.to_string());
                }
            }
            Ok(out)
        }
        Ok(Preferences {
            favorites: read(entries, "favorites", MAX_FAVORITES)?,
            recent: read(entries, "recent", MAX_RECENT)?,
        })
    }

    pub fn save(&self, files: &dyn ConfigFiles) -> Result<(), StoreError> {
        let mut entries = read_properties(files, PREFS_FILE, true)?;
        Self::from_entries(&entries)?;
        for (prefix, ids, limit) in [("favorites", &self.favorites, MAX_FAVORITES), ("recent", &self.recent, MAX_RECENT)] {
            let key = format!("{prefix}.count");
            let old = lookup(&entries, &key).unwrap_or("0").trim().parse::<usize>()
                .map_err(|_| invalid("Invalid preference count"))?;
            if old > limit || ids.len() > limit || ids.iter().any(|id| id.trim().is_empty()) {
                return Err(invalid("Invalid or oversized preferences; original preserved"));
            }
            // Only indexed records inside the previous count belong to this store.
            entries.retain(|(k, _)| k != &key && !k.split_once('.').is_some_and(|(p, suffix)| {
                p == prefix && suffix.parse::<usize>().is_ok_and(|i| i < old && i.to_string() == suffix)
            }));
            entries.push((key, ids.len().to_string()));
            for (i, id) in ids.iter().enumerate() {
                let key = format!("{prefix}.{i}");
                if i >= old && lookup(&entries, &key).is_some() {
                    return Err(invalid("Conflicting preference index; original preserved"));
                }
                entries.push((key, id.clone()));
            }
        }
        write_properties_file(files, PREFS_FILE, &entries, "Spotlight preferences")
    }

    /// Kotlin toggleFavorite: remove if present, else add + evict oldest.
    /// Returns whether the id is now a favorite.
    pub fn toggle_favorite(&mut self, id: &str) -> Result<bool, StoreError> {
        if id.is_empty() || id.chars().all(char::is_whitespace) {
            return Err(invalid("Blank preference ID"));
        }
        if let Some(pos) = self.favorites.iter().position(|f| f == id) {
            self.favorites.remove(pos);
            return Ok(false);
        }
        self.favorites.push(id.to_string());
        if self.favorites.len() > MAX_FAVORITES {
            self.favorites.remove(0);
        }
        Ok(true)
    }

    /// Kotlin recordRecent: MRU front, dedupe, take 60.
    pub fn record_recent(&mut self, id: &str) -> Result<(), StoreError> {
        if id.is_empty() || id.chars().all(char::is_whitespace) {
            return Err(invalid("Blank preference ID"));
        }
        self.recent.retain(|r| r != id);
        self.recent.insert(0, id.to_string());
        self.recent.truncate(MAX_RECENT);
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// SHA-256 (kit ids) — hand-rolled until the sha2 lock lands
// ---------------------------------------------------------------------------

const SHA256_K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

pub(crate) fn sha256_hex(data: &[u8]) -> String {
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    ];
    let mut msg = data.to_vec();
    let bit_len = (data.len() as u64).wrapping_mul(8);
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());
    for block in msg.chunks(64) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes(block[i * 4..i * 4 + 4].try_into().unwrap());
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = h;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ (!e & g);
            let t1 = hh
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(SHA256_K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);
            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(t1);
            d = c;
            c = b;
            b = a;
            a = t1.wrapping_add(t2);
        }
        for (slot, v) in h.iter_mut().zip([a, b, c, d, e, f, g, hh]) {
            *slot = slot.wrapping_add(v);
        }
    }
    h.iter().map(|v| format!("{v:08x}")).collect()
}

// ---------------------------------------------------------------------------
// Tests — in-memory ConfigFiles mock (SDK testing::FakeHost has no file fake)
// ---------------------------------------------------------------------------

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use mod_api::ConfigEntry;
    use std::cell::RefCell;

    pub struct MockFiles {
        inner: RefCell<BTreeMap<String, Vec<u8>>>,
        fail_write: std::cell::Cell<Option<&'static str>>,
    }

    impl MockFiles {
        pub fn new() -> Self {
            MockFiles { inner: RefCell::new(BTreeMap::new()), fail_write: Default::default() }
        }

        pub fn put(&self, path: &str, bytes: Vec<u8>) {
            self.inner.borrow_mut().insert(path.to_string(), bytes);
        }

        pub fn get(&self, path: &str) -> Option<Vec<u8>> {
            self.inner.borrow().get(path).cloned()
        }

        pub fn names(&self) -> Vec<String> {
            self.inner.borrow().keys().cloned().collect()
        }
    }

    impl ConfigFiles for MockFiles {
        fn read(&self, file: &ConfigPath) -> Result<Vec<u8>, ConfigFileError> {
            self.inner
                .borrow()
                .get(file.as_str())
                .cloned()
                .ok_or(ConfigFileError::NotFound)
        }

        fn write(&self, file: &ConfigPath, bytes: &[u8]) -> Result<(), ConfigFileError> {
            if self.fail_write.get().is_some_and(|prefix| file.as_str().starts_with(prefix)) {
                return Err(ConfigFileError::Io("Injected write failure".into()));
            }
            self.inner.borrow_mut().insert(file.as_str().to_string(), bytes.to_vec());
            Ok(())
        }

        fn list(
            &self,
            folder: &ConfigPath,
            after: Option<&str>,
            limit: u32,
        ) -> Result<Vec<ConfigEntry>, ConfigFileError> {
            // Other suites supply their own listings over this shared byte store.
            if folder.as_str().split('/').next() != Some(VAULT_DIR) { return Ok(Vec::new()); }
            let prefix = format!("{}/", folder.as_str());
            let mut entries = BTreeMap::new();
            let files = self.inner.borrow();
            for (path, bytes) in files.iter() {
                let Some(tail) = path.strip_prefix(&prefix) else { continue };
                if let Some((dir, _)) = tail.split_once('/') {
                    entries.insert(dir, (ConfigEntryKind::Folder, 0));
                } else {
                    entries.insert(tail, (ConfigEntryKind::File, bytes.len() as u64));
                }
            }
            // SDK records are non-exhaustive; construct via their wire fields.
            Ok(entries.into_iter().filter(|(name, _)| *name > after.unwrap_or(""))
                .take(limit as usize).map(|(name, (kind, len))| {
                    let mut w = mod_api::wire::Writer::new();
                    w.put_str(name);
                    w.put(&kind);
                    w.put(&len);
                    w.put(&0u64);
                    mod_api::wire::Reader::decode(w.bytes()).unwrap()
                }).collect())
        }

        fn stat(&self, path: &ConfigPath) -> Result<Option<mod_api::ConfigStat>, ConfigFileError> {
            if !path.as_str().starts_with("item-storage/") { return Ok(None); }
            Ok(self.inner.borrow().get(path.as_str()).map(|bytes| {
                let mut w = mod_api::wire::Writer::new();
                w.put(&ConfigEntryKind::File);
                w.put(&(bytes.len() as u64));
                w.put(&0u64);
                mod_api::wire::Reader::decode(w.bytes()).unwrap()
            }))
        }

        fn delete(&self, file: &ConfigPath) -> Result<(), ConfigFileError> {
            self.inner
                .borrow_mut()
                .remove(file.as_str())
                .map(|_| ())
                .ok_or(ConfigFileError::NotFound)
        }
    }

    fn loc(id: &str, name: &str, scope: &str) -> SavedLocation {
        SavedLocation {
            id: id.into(),
            name: name.into(),
            x: 1.5,
            y: 64.0,
            z: -3.25,
            dimension: "minecraft:overworld".into(),
            scope: scope.into(),
        }
    }

    #[test]
    fn mutf8_roundtrip_and_java_bytes() {
        for s in ["", "abc", "a\0b", "é\u{07FF}\u{0800}", "😀𝄞", "a\u{2028}b"] {
            let mut w = StorageWriter::new();
            w.utf(s).unwrap();
            let bytes = w.finish();
            assert_eq!(StorageReader::new(&bytes).utf().unwrap(), s, "{s:?}");
        }
        // Java writeUTF("a\0b") = 00 04 61 C0 80 62
        let mut w = StorageWriter::new();
        w.utf("a\0b").unwrap();
        assert_eq!(w.finish(), [0x00u8, 0x04, 0x61, 0xC0, 0x80, 0x62]);
        // Supplementary char is CESU-8 (two 3-byte surrogates), not 4-byte UTF-8.
        let mut w = StorageWriter::new();
        w.utf("😀").unwrap();
        assert_eq!(w.finish().len(), 2 + 6);
        // 4-byte UTF-8 lead is malformed for readUTF.
        assert!(mutf8_decode(&[0xF0, 0x9F, 0x98, 0x80]).is_err());
        assert!(mutf8_decode(&[0xC0]).is_err());
        assert!(mutf8_decode(&[0xE0, 0x80]).is_err());
        // Lone surrogate cannot become a Rust String.
        assert!(mutf8_decode(&[0xED, 0xA0, 0x80]).is_err());
    }

    #[test]
    fn text_validation_matches_core_storage() {
        assert!(text("ok", "L", 128).is_ok());
        assert!(text("", "L", 128).is_err());
        assert!(text("   ", "L", 128).is_err());
        assert!(text("a\u{0000}b", "L", 128).is_err());
        assert!(text("a\nb", "L", 128).is_err());
        assert!(text(&"x".repeat(129), "L", 128).is_err());
        // Limit counts UTF-16 units: 65 emoji = 130 units > 128.
        assert!(text(&"😀".repeat(65), "L", 128).is_err());
        assert!(text(&"😀".repeat(64), "L", 128).is_ok());
    }

    #[test]
    fn locations_roundtrip_list_and_limits() {
        let files = MockFiles::new();
        let mut store = Locations::default();
        store.put(loc("b", "Beta", "world")).unwrap();
        store.put(loc("a", "Alpha", "world")).unwrap();
        store.put(loc("c", "Other", "elsewhere")).unwrap();
        store.save(&files).unwrap();
        let loaded = Locations::load(&files).unwrap();
        assert_eq!(loaded.records.len(), 3);
        let names: Vec<&str> = loaded.list("world").unwrap().iter().map(|l| l.name.as_str()).collect();
        assert_eq!(names, ["Alpha", "Beta"]);
        assert!(loaded.list("  ").is_err());
        // put replaces by (scope, id).
        let mut store = loaded;
        store.put(loc("a", "Renamed", "world")).unwrap();
        assert_eq!(store.records.len(), 3);
        store.remove("world", "a").unwrap();
        assert_eq!(store.records.len(), 2);
    }

    #[test]
    fn locations_reject_bad_files_and_preserve_original() {
        let files = MockFiles::new();
        // Missing file → empty store.
        assert!(Locations::load(&files).unwrap().records.is_empty());
        let mut store = Locations::default();
        store.put(loc("a", "A", "s")).unwrap();
        store.save(&files).unwrap();
        let good = files.get(LOCATIONS_FILE).unwrap();
        // Trailing byte.
        let mut bad = good.clone();
        bad.push(0);
        files.put(LOCATIONS_FILE, bad.clone());
        assert!(Locations::load(&files).is_err());
        assert_eq!(files.get(LOCATIONS_FILE), Some(bad)); // original preserved
        // Bad magic.
        files.put(LOCATIONS_FILE, vec![0x00, 0x01, 0x78, 0x00, 0x00, 0x00, 0x00]);
        assert!(Locations::load(&files).is_err());
        // Duplicate (scope, id).
        let mut w = StorageWriter::new();
        w.utf("spotlight.locations.1").unwrap();
        w.i32(2);
        for _ in 0..2 {
            w.utf("a").unwrap();
            w.utf("A").unwrap();
            w.f64(0.0);
            w.f64(0.0);
            w.f64(0.0);
            w.utf("minecraft:overworld").unwrap();
            w.utf("s").unwrap();
        }
        files.put(LOCATIONS_FILE, w.finish());
        assert!(Locations::load(&files).is_err());
        // Non-finite coordinate.
        let mut store = Locations::default();
        store.records.push(SavedLocation { x: f64::NAN, ..loc("a", "A", "s") });
        assert!(store.save(&files).is_err());
        // Recovery copy was written for the corrupt loads.
        assert!(files
            .names()
            .iter()
            .any(|n| n.starts_with("spotlight-locations-recovery-")));
    }

    #[test]
    fn macros_utf16_templates_roundtrip() {
        let files = MockFiles::new();
        let mut store = Macros::default();
        store.put(Macro {
            id: "m1".into(),
            name: "Zed".into(),
            template: "/say {Argument=message:text} 😀".into(),
        }).unwrap();
        store.put(Macro { id: "m0".into(), name: "Alpha".into(), template: "/tp {Position}".into() }).unwrap();
        store.save(&files).unwrap();
        let loaded = Macros::load(&files).unwrap();
        assert_eq!(loaded.records.len(), 2);
        let names: Vec<&str> = loaded.list().iter().map(|m| m.name.as_str()).collect();
        assert_eq!(names, ["Alpha", "Zed"]);
        assert!(loaded.records.iter().any(|m| m.template.contains('😀')));
        // Path-like ids refused.
        for bad in [".", "..", "a/b", "a\\b"] {
            assert!(store.put(Macro { id: bad.into(), name: "n".into(), template: "/x".into() }).is_err());
        }
        // Template length cap in UTF-16 units.
        assert!(store.put(Macro {
            id: "big".into(),
            name: "n".into(),
            template: "😀".repeat(16385), // 32770 units
        }).is_err());
    }

    #[test]
    fn banners_draft_history_and_caps() {
        let files = MockFiles::new();
        let mut store = Banners::default();
        assert_eq!(store.draft.base, "WHITE");
        store.draft = BannerDraft {
            base: "RED".into(),
            layers: vec![BannerLayer { pattern: "minecraft:stripe_bottom".into(), dye: "BLUE".into() }],
        };
        for i in 0..60 {
            store.push_history(BannerHistoryEntry {
                id: format!("00000000-0000-0000-0000-{i:012}"),
                draft: store.draft.clone(),
                shield: i % 2 == 0,
                timestamp_millis: i,
            });
        }
        assert_eq!(store.history.len(), MAX_HISTORY);
        assert_eq!(store.history.last().unwrap().timestamp_millis, 59);
        store.save(&files).unwrap();
        let loaded = Banners::load(&files).unwrap();
        assert_eq!(loaded, store);
        // Unknown dye refused.
        let mut bad = store.clone();
        bad.draft.base = "CHARTREUSE".into();
        assert!(bad.save(&files).is_err());
        // Non-UUID history id refused.
        let mut bad = store.clone();
        bad.history[0].id = "not-a-uuid".into();
        assert!(bad.save(&files).is_err());
    }

    #[test]
    fn vault_kits_sha256_ids_and_roundtrip() {
        let files = MockFiles::new();
        let mut vault = Vault::default();
        let items = vec![SlottedStack {
            slot: 0,
            stack: StackRef { id: "minecraft:stone".into(), count: 64, components: String::new() },
        }];
        let id = vault.save_kit("  My Kit  ", items.clone()).unwrap();
        assert_eq!(id, sha256_hex(b"My Kit"));
        assert_eq!(vault.kits[0].name, "My Kit");
        assert_eq!(vault.kits[0].saved_slots, 41);
        // Duplicate name refused.
        assert!(vault.save_kit("My Kit", items.clone()).is_err());
        // Slot out of kit range refused.
        assert!(vault.save_kit("Bad", vec![SlottedStack { slot: 41, stack: items[0].stack.clone() }]).is_err());
        vault.pages.push(VaultPage { number: 1, name: "Page 1".into(), items });
        vault.save(&files).unwrap();
        assert_eq!(vault.revision, 1);
        let loaded = Vault::load(&files).unwrap();
        assert_eq!(loaded.kits, vault.kits);
        assert_eq!(loaded.pages, vault.pages);
        assert_eq!(loaded.revision, 1);
        assert_eq!(loaded.page(7).name, "Page 7");
        assert!(vault.delete_kit(&id));
        assert!(!vault.delete_kit(&id));
        // Unknown version refused, original preserved.
        let mut bytes = files.get(VAULT_FILE).unwrap();
        // Version int sits right after the magic UTF (2 + 18 bytes).
        let magic_len = 2 + "spotlight.vault.1".len();
        bytes[magic_len] = 9;
        files.put(VAULT_FILE, bytes.clone());
        assert!(Vault::load(&files).is_err());
        assert_eq!(files.get(VAULT_FILE), Some(bytes));
    }

    #[test]
    fn vault_save_rejects_unreadable_state_and_preserves_file() {
        let files = MockFiles::new();
        let mut vault = Vault::default();
        vault.save(&files).unwrap();
        let original = files.get(VAULT_FILE).unwrap();
        let page = VaultPage { number: 1, name: "Page".into(), items: vec![] };
        vault.pages = vec![page.clone(), page];
        assert!(vault.save(&files).is_err());
        vault.pages = vec![VaultPage { number: i32::MAX as u32 + 1, name: "Page".into(), items: vec![] }];
        assert!(vault.save(&files).is_err());
        vault.pages.clear();
        vault.kits.push(Kit { id: "kit".into(), name: "Kit".into(), version: 2, saved_slots: 41, items: vec![] });
        assert!(vault.save(&files).is_err());
        assert_eq!(vault.revision, 1);
        assert_eq!(files.get(VAULT_FILE).unwrap(), original);
    }

    #[test]
    fn vault_v1_upgrade_and_restore_are_lossless_and_monotonic() {
        let f = MockFiles::new();
        let mut w = StorageWriter::new();
        w.utf("spotlight.vault.1").unwrap();
        w.i32(1);
        w.i64(7);
        w.i32(1);
        w.i32(i32::MAX);
        w.utf("Legacy").unwrap();
        w.i32(1);
        w.i32(53);
        w.utf("mod:stone").unwrap();
        w.i32(1);
        w.utf("{opaque:'🪨'}").unwrap();
        w.i32(0);
        let original = w.finish();
        f.put(VAULT_FILE, original.clone());
        f.put("item-storage/vault.nbt", vec![31, 139, 8]);
        let mut v = Vault::load(&f).unwrap();
        let legacy = v.clone();
        assert_eq!(v.pages_revision, 0);
        v.save(&f).unwrap();
        assert_eq!(f.get(VAULT_FILE), Some(original.clone()));
        let stack = v.pages[0].items[0].stack.clone();
        let edit = |v: &mut Vault| {
            v.pages[0].items.clear();
            v.cursor = Some(stack.clone());
            v.cursor_source = Some((i32::MAX as u32, 53));
            v.local_inventory = vec![SlottedStack { slot: 35, stack: stack.clone() }];
            v.archive.push(stack.clone());
            Ok(())
        };
        f.fail_write.set(Some(VAULT_FILE));
        assert!(v.mutate(&f, edit).is_err());
        assert_eq!(v, legacy);
        assert_eq!(f.get(VAULT_FILE), Some(original.clone()));
        assert!(Vault::history(&f).unwrap().is_empty());
        f.fail_write.set(None);
        v.mutate(&f, edit).unwrap();
        assert_eq!((v.revision, v.pages_revision), (8, 1));
        assert_eq!(Vault::load(&f).unwrap(), v);
        let names = Vault::history(&f).unwrap();
        assert_eq!(names.len(), 2);
        assert_eq!(f.get(&format!("item-storage/{}", names[0])), Some(original));
        assert_eq!(Vault::read_revision(&f, &names[0]).unwrap(), legacy);
        assert!(v.restore_revision(&f, &names[0]).is_err());
        v.mutate(&f, |v| {
            v.cursor = None;
            v.cursor_source = None;
            v.save_kit("New", vec![])
        }).unwrap();
        assert_eq!((v.revision, v.pages_revision), (9, 1));
        v.restore_revision(&f, &names[0]).unwrap();
        assert_eq!(v, Vault { revision: 10, pages_revision: 2, ..legacy });
        assert_eq!(f.get("item-storage/vault.nbt"), Some(vec![31, 139, 8]));
        v.restore_revision(&f, &names[1]).unwrap();
        assert_eq!(v.cursor, Some(stack));
        assert_eq!(v, Vault::load(&f).unwrap());
    }

    #[test]
    fn vault_corruption_stale_writes_and_missing_current_fail_closed() {
        let f = MockFiles::new();
        let mut v = Vault::default();
        v.pages.push(v.page(1));
        v.save(&f).unwrap();
        let mut stale = v.clone();
        v.pages[0].name = "Next".into();
        v.save(&f).unwrap();
        assert!(stale.save(&f).is_err());
        let names = Vault::history(&f).unwrap();
        assert!(v.restore_revision(&f, &format!("../{}", names[0])).is_err());
        let old = f.get(VAULT_FILE).unwrap();
        let latest = format!("item-storage/{}", names[1]);
        let conflicting = stale.encode(v.revision, v.pages_revision).unwrap();
        f.put(&latest, conflicting.clone());
        assert!(v.mutate(&f, |draft| { draft.pages.clear(); Ok(()) }).is_err());
        assert_eq!(f.get(&latest), Some(conflicting));
        assert_eq!(f.get(VAULT_FILE), Some(old.clone()));
        f.put(&latest, old.clone());
        let path = format!("item-storage/{}", names[0]);
        f.put(&path, old.clone());
        assert!(v.restore_revision(&f, &names[0]).is_err());
        f.put(&path, vec![0]);
        assert!(v.restore_revision(&f, &names[0]).is_err());
        assert_eq!(f.get(VAULT_FILE), Some(old.clone()));
        let mut bad = old;
        bad.push(0);
        f.put(VAULT_FILE, bad.clone());
        assert!(Vault::load(&f).is_err());
        assert!(v.restore_revision(&f, &names[1]).is_err());
        assert!(v.save(&f).is_err());
        assert_eq!(f.get(VAULT_FILE), Some(bad.clone()));
        assert_eq!(f.get("item-storage/vault-recovery.dat"), Some(bad));
        assert_eq!(Vault::read_revision(&f, &names[1]).unwrap(), v);
        f.delete(&ConfigPath::new(VAULT_FILE).unwrap()).unwrap();
        let mut empty = Vault::default();
        assert!(empty.save(&f).is_err());
        empty.restore_revision(&f, &names[1]).unwrap();
        assert_eq!(empty.revision, 3);
        assert_eq!(empty.pages, v.pages);
        assert_eq!(f.get(&path), Some(vec![0]));
    }

    #[test]
    fn vault_eviction_only_after_commit_protects_latest_and_counts_exports() {
        let f = MockFiles::new();
        let mut v = Vault::default();
        v.pages.push(v.page(1));
        for i in 0..102 {
            v.pages[0].name = format!("Page {i:03}");
            v.save(&f).unwrap();
        }
        let names = Vault::history(&f).unwrap();
        assert_eq!(names.len(), 100);
        assert_eq!(revision_number(&names[0]), Some(3));
        f.put("item-storage/exports/user.nbt", vec![0; 100]);
        let len = f.get(VAULT_FILE).unwrap().len() as u64;
        let cap = 4 * len + 100;
        let before = f.inner.borrow().clone();
        let mut draft = v.clone();
        draft.pages[0].name = "Page 200".into();
        assert!(draft.commit(&f, cap - 1, false).is_err());
        for prefix in ["item-storage/revision-", VAULT_FILE] {
            f.fail_write.set(Some(prefix));
            assert!(draft.commit(&f, cap, false).is_err());
            assert_eq!(draft.revision, v.revision);
            assert_eq!(draft.pages_revision, v.pages_revision);
            assert_eq!(*f.inner.borrow(), before);
        }
        f.fail_write.set(None);
        draft.commit(&f, cap, false).unwrap();
        let history = Vault::history(&f).unwrap();
        assert_eq!(history.len(), 2);
        assert_eq!(history[0], names[99]);
        assert_eq!(Vault::read_revision(&f, &history[0]).unwrap(), v);
        assert_eq!(Vault::load(&f).unwrap(), draft);
        assert_eq!(f.get("item-storage/exports/user.nbt"), Some(vec![0; 100]));
    }

    #[test]
    fn vault_revision_and_size_bounds_reject_without_publication() {
        let f = MockFiles::new();
        let mut v = Vault::default();
        f.put(VAULT_FILE, v.encode(i64::MAX, 0).unwrap());
        let mut full = Vault::load(&f).unwrap();
        full.pages.push(full.page(1));
        assert!(full.save(&f).is_err());
        assert!(Vault::decode(&v.encode(-1, 0).unwrap()).is_err());
        assert!(Vault::decode(&v.encode(1, 2).unwrap()).is_err());
        assert!(Vault::decode(&vec![0; VAULT_MAX_BYTES + 1]).is_err());
        let f = MockFiles::new();
        v.cursor_source = Some((1, 0));
        assert!(v.save(&f).is_err());
        v.cursor_source = None;
        let stack = StackRef { id: "mod:item".into(), count: 1, components: "x".repeat(65535) };
        v.local_inventory.push(SlottedStack { slot: 36, stack: stack.clone() });
        assert!(v.save(&f).is_err());
        v.local_inventory.clear();
        v.archive = vec![stack; 256];
        assert!(v.save(&f).is_err());
        assert!(f.names().is_empty());
    }

    #[test]
    fn vault_load_accepts_own_large_files() {
        let files = MockFiles::new();
        let mut vault = Vault::default();
        for number in 1..=40 {
            vault.pages.push(VaultPage { number, name: "Page".into(), items: vec![SlottedStack {
                slot: 0, stack: StackRef { id: "minecraft:stone".into(), count: 1, components: "x".repeat(60_000) },
            }] });
        }
        vault.save(&files).unwrap();
        assert!(files.get(VAULT_FILE).unwrap().len() > MAX_BYTES);
        assert_eq!(Vault::load(&files).unwrap().pages, vault.pages);
    }

    #[test]
    fn sha256_known_answers() {
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex(b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        );
    }

    #[test]
    fn properties_parse_escapes_comments_continuations() {
        let parsed = parse_properties(
            "# comment\n! also comment\na=1\nb : two\nc=three\\\n  continued\nkey\\=with\\:sep=v\nuni=\\u00e9\\ud83d\\ude00\nesc=\\t\\n\\\\\n",
        )
        .unwrap();
        let get = |k: &str| parsed.iter().find(|(key, _)| key == k).map(|(_, v)| v.as_str());
        assert_eq!(get("a"), Some("1"));
        assert_eq!(get("b"), Some("two"));
        assert_eq!(get("c"), Some("threecontinued"));
        assert_eq!(get("key=with:sep"), Some("v"));
        assert_eq!(get("uni"), Some("é😀"));
        assert_eq!(get("esc"), Some("\t\n\\"));
        // Later duplicate wins.
        let parsed = parse_properties("x=1\nx=2\n").unwrap();
        assert_eq!(parsed, vec![("x".to_string(), "2".to_string())]);
        assert!(parse_properties("bad=\\u00zz\n").is_err());
    }

    #[test]
    fn properties_writer_roundtrip_ascii() {
        let entries = vec![
            ("key with space".to_string(), " leading".to_string()),
            ("é😀".to_string(), "a=b:c#d!e".to_string()),
        ];
        let text = write_properties(&entries, "Spotlight preferences");
        assert!(text.is_ascii());
        assert!(text.starts_with("# Spotlight preferences\n"));
        assert_eq!(parse_properties(&text).unwrap(), entries);
    }

    #[test]
    fn command_settings_java_v1_v2_roundtrip_preserves_aliases_and_options() {
        use crate::settings::hotkeys::{HotkeySettings, HotkeyContext, HotkeyAction};
        let f = MockFiles::new();
        // Exact DataOutputStream layout: magic UTF, count int, three UTF strings.
        let mut java = StorageWriter::new();
        java.utf("spotlight.commands.1").unwrap(); java.i32(1);
        java.utf("spotlight:test").unwrap(); java.utf("test").unwrap(); java.utf("control+return").unwrap();
        f.put(COMMANDS_FILE, java.finish());
        let mut settings = CommandSettings::load(&f).unwrap();
        assert_eq!(settings.binding("spotlight:test").unwrap().chord, "CTRL+ENTER");
        assert_eq!(settings.resolve_alias(" TEST "), Some("spotlight:test"));
        let options = HotkeySettings { context: HotkeyContext::Any, activate_on: HotkeyAction::Both,
            allow_extra_keys: false, order_sensitive: true, exclusive: true, cancel: true };
        settings.set_hotkey(&f, "spotlight:test", "shift+ctrl+K", options).unwrap();
        let bytes = f.get(COMMANDS_FILE).unwrap();
        let mut reader = StorageReader::new(&bytes);
        assert_eq!(reader.utf().unwrap(), "spotlight.commands.2");
        assert_eq!(reader.i32().unwrap(), 1);
        assert_eq!(reader.utf().unwrap(), "spotlight:test");
        assert_eq!(reader.utf().unwrap(), "test");
        assert_eq!(reader.utf().unwrap(), "CTRL+SHIFT+K");
        assert_eq!(reader.take(3).unwrap(), &[2, 2, 14]);
        reader.finish().unwrap();
        let mut restored = CommandSettings::load(&f).unwrap();
        assert_eq!(restored.binding("spotlight:test").unwrap().options, options);
        assert!(restored.set_hotkey(&f, "duplicate", "ctrl+shift+k", Default::default()).is_err());
        assert_eq!(f.get(COMMANDS_FILE).unwrap(), bytes);
        assert!(restored.set_alias(&f, "duplicate", "test").is_err());
        restored.set_hotkey(&f, "spotlight:test", "", options).unwrap();
        assert_eq!(restored.resolve_alias("test"), Some("spotlight:test"));
        let bytes = f.get(COMMANDS_FILE).unwrap();
        assert_eq!(StorageReader::new(&bytes).utf().unwrap(), "spotlight.commands.1");
        assert_eq!(restored.binding("spotlight:test").unwrap().options, HotkeySettings::default());
        restored.set_alias(&f, "spotlight:test", "").unwrap();
        assert!(CommandSettings::load(&f).unwrap().bindings().next().is_none());
    }

    #[test]
    fn command_settings_reject_malformed_data_without_replacing_it() {
        for (context, action, flags) in [(3, 0, 1), (0, 3, 1), (0, 0, 16)] {
            let f = MockFiles::new();
            let mut java = StorageWriter::new();
            java.utf("spotlight.commands.2").unwrap(); java.i32(1);
            java.utf("command").unwrap(); java.utf("").unwrap(); java.utf("K").unwrap();
            java.buf.extend_from_slice(&[context, action, flags]);
            let bytes = java.finish();
            f.put(COMMANDS_FILE, bytes.clone());
            assert!(CommandSettings::load(&f).is_err());
            assert_eq!(f.get(COMMANDS_FILE).unwrap(), bytes);
        }
        for (ids, aliases, chords) in [
            (["a", "a"], ["one", "two"], ["K", "L"]),
            (["a", "b"], ["one", "one"], ["K", "L"]),
            (["a", "b"], ["one", "two"], ["K", "K"]),
            (["a", "b"], ["one", ""], ["K", ""]),
        ] {
            let f = MockFiles::new();
            let mut java = StorageWriter::new();
            java.utf("spotlight.commands.1").unwrap(); java.i32(2);
            for index in 0..2 {
                java.utf(ids[index]).unwrap(); java.utf(aliases[index]).unwrap(); java.utf(chords[index]).unwrap();
            }
            let bytes = java.finish(); f.put(COMMANDS_FILE, bytes.clone());
            assert!(CommandSettings::load(&f).is_err());
            assert_eq!(f.get(COMMANDS_FILE).unwrap(), bytes);
        }
        let f = MockFiles::new();
        let mut java = StorageWriter::new();
        java.utf("spotlight.commands.1").unwrap(); java.i32(1025);
        f.put(COMMANDS_FILE, java.finish());
        assert!(CommandSettings::load(&f).is_err());
        f.put(COMMANDS_FILE, vec![0; MAX_BYTES + 1]);
        assert!(CommandSettings::load(&f).is_err());
        f.put(COMMANDS_FILE, vec![0, 1, b'x']);
        assert!(CommandSettings::load(&f).is_err());
        let mut java = StorageWriter::new();
        java.utf("spotlight.commands.1").unwrap(); java.i32(0); java.boolean(false);
        f.put(COMMANDS_FILE, java.finish());
        assert!(CommandSettings::load(&f).is_err());
    }

    #[test]
    fn supplemental_settings_defaults_validation_and_unknown_key_preservation() {
        let f = MockFiles::new();
        assert_eq!(SpotlightOptions::load(&f).unwrap(), SpotlightOptions::default());
        f.put(SETTINGS_FILE, b"custom=preserved\ncloseOnOpenKey=false\nretainChatHistory=true\nsidePreview=true\npaletteSize=150\nanimationSpeed=201\n".to_vec());
        let options = SpotlightOptions::load(&f).unwrap();
        assert!(!options.close_on_open_key && options.retain_chat_history && options.side_preview);
        assert_eq!(options.palette_size, 150);
        assert_eq!(options.animation_speed, 100);
        SpotlightSettings::default().save(&f).unwrap();
        assert_eq!(SpotlightOptions::load(&f).unwrap(), options);
        options.save(&f).unwrap();
        let entries = settings_entries(&f, false).unwrap();
        assert_eq!(lookup(&entries, "custom"), Some("preserved"));
        assert_eq!(lookup(&entries, "paletteSize"), Some("150"));
        assert_eq!(lookup(&entries, "animationSpeed"), Some("201"));
        let bytes = f.get(SETTINGS_FILE).unwrap();
        assert!(SpotlightOptions { palette_size: 49, ..options }.save(&f).is_err());
        assert_eq!(f.get(SETTINGS_FILE).unwrap(), bytes);
        for key in ["closeOnOpenKey", "retainChatHistory", "sidePreview"] {
            f.put(SETTINGS_FILE, format!("{key}=maybe\n").into_bytes());
            assert!(SpotlightOptions::load(&f).is_err());
        }
        f.put(SETTINGS_FILE, vec![b' '; SETTINGS_MAX_BYTES as usize + 1]);
        assert!(SpotlightOptions::load(&f).is_err());
        assert!(options.save(&f).is_err());
        assert!(SpotlightSettings::default().save(&f).is_err());
    }

    #[test]
    fn property_updates_keep_foreign_keys_and_refuse_ambiguous_or_failed_writes() {
        let f = MockFiles::new();
        let extra = b"foreign\\:key=caf\xe9\\\r\n  !\r";
        f.put(MUSIC_FILE, [extra.as_slice(), b"endless=false\r"].concat());
        MusicPrefs { endless: true }.save(&f).unwrap();
        f.put(PREFS_FILE, [extra.as_slice(), b"recent.count=1\rrecent.0=old\rrecent.extra=value\r"].concat());
        Preferences::default().save(&f).unwrap();
        let prefs = read_properties(&f, PREFS_FILE, false).unwrap();
        assert_eq!(lookup(&prefs, "recent.0"), None);
        assert_eq!(lookup(&prefs, "recent.extra"), Some("value"));
        f.put(SETTINGS_FILE, [extra.as_slice(), b"animations=false\rreplaceCommandKey=true\r"].concat());
        SpotlightOptions::default().save(&f).unwrap();
        let settings = SpotlightSettings::load(&f).unwrap();
        assert!(settings.replace_command_key && !settings.animations);
        for path in [SETTINGS_FILE, PREFS_FILE, MUSIC_FILE] {
            let entries = read_properties(&f, path, false).unwrap();
            assert_eq!(lookup(&entries, "foreign:key"), Some("café!"));
        }
        for (path, bad) in [
            (MUSIC_FILE, "endless=yes"), (MUSIC_FILE, "bad=\\u+123"),
            (PREFS_FILE, "favorites.count=1"), (PREFS_FILE, "bad=abc\\"),
            (SETTINGS_FILE, "animations=maybe"), (SETTINGS_FILE, "sidePreview=1"),
            (SETTINGS_FILE, "key=old\nk\\u0065y=new"),
        ] {
            f.put(path, bad.as_bytes().to_vec());
            match path {
                MUSIC_FILE => assert!(MusicPrefs::default().save(&f).is_err()),
                PREFS_FILE => assert!(Preferences::default().save(&f).is_err()),
                _ => {
                    assert!(SpotlightSettings::default().save(&f).is_err());
                    assert!(SpotlightOptions::default().save(&f).is_err());
                }
            }
            assert_eq!(f.get(path).unwrap(), bad.as_bytes());
        }
        f.put(SETTINGS_FILE, extra.to_vec());
        f.fail_write.set(Some(SETTINGS_FILE));
        assert!(settings.save(&f).is_err());
        assert_eq!(f.get(SETTINGS_FILE).unwrap(), extra);
    }

    #[test]
    fn settings_and_music_strict_booleans() {
        let files = MockFiles::new();
        assert_eq!(SpotlightSettings::load(&files).unwrap(), SpotlightSettings::default());
        assert_eq!(MusicPrefs::load(&files).unwrap(), MusicPrefs::default());
        let s = SpotlightSettings { replace_command_key: true, animations: false, grid_mode: true, auto_run_argument_free_macros: true, retain_clipboard_history: true, recommendations: false };
        s.save(&files).unwrap();
        assert_eq!(SpotlightSettings::load(&files).unwrap(), s);
        let m = MusicPrefs { endless: true };
        m.save(&files).unwrap();
        assert_eq!(MusicPrefs::load(&files).unwrap(), m);
        // Strict boolean: "1" refused.
        files.put(SETTINGS_FILE, b"animations=1\n".to_vec());
        assert!(SpotlightSettings::load(&files).is_err());
        // File cap.
        files.put(SETTINGS_FILE, vec![b'x'; 65537]);
        assert!(SpotlightSettings::load(&files).is_err());
    }

    #[test]
    fn preferences_fifo_mru_and_load_rules() {
        let files = MockFiles::new();
        let mut prefs = Preferences::default();
        for i in 0..130 {
            assert!(prefs.toggle_favorite(&format!("f{i}")).unwrap());
        }
        assert_eq!(prefs.favorites.len(), 128);
        assert_eq!(prefs.favorites[0], "f2"); // FIFO evicted f0, f1
        assert!(!prefs.toggle_favorite("f2").unwrap());
        assert_eq!(prefs.favorites.len(), 127);
        for i in 0..65 {
            prefs.record_recent(&format!("r{i}")).unwrap();
        }
        assert_eq!(prefs.recent.len(), 60);
        assert_eq!(prefs.recent[0], "r64");
        prefs.record_recent("r60").unwrap(); // dedupe + move to front
        assert_eq!(prefs.recent[0], "r60");
        assert_eq!(prefs.recent.len(), 60);
        prefs.save(&files).unwrap();
        assert_eq!(Preferences::load(&files).unwrap(), prefs);
        // Load: negative count, blank entry, missing entry all refused.
        files.put(PREFS_FILE, b"favorites.count=-1\n".to_vec());
        assert!(Preferences::load(&files).is_err());
        files.put(PREFS_FILE, b"favorites.count=1\nfavorites.0=  \n".to_vec());
        assert!(Preferences::load(&files).is_err());
        files.put(PREFS_FILE, b"recent.count=2\nrecent.0=a\n".to_vec());
        assert!(Preferences::load(&files).is_err());
        // Count above cap truncates; duplicates collapse.
        files.put(PREFS_FILE, b"recent.count=3\nrecent.0=a\nrecent.1=a\nrecent.2=b\n".to_vec());
        assert_eq!(Preferences::load(&files).unwrap().recent, ["a", "b"]);
        assert!(prefs.toggle_favorite(" ").is_err());
    }
}
