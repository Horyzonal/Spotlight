//! Per-world visited inventories. Keep one `SharedInventoryIndex` in app::State, not in a screen.
//! lib.rs: `mod inventory_index;`; screens/mod.rs: `pub mod inventory_search;`.
//! client_tick_post: `index.borrow_mut().tick(host, now_ms)` before refreshing the catalog.
//! client_connection_init / client_disconnecting: `index.borrow_mut().disconnect()`.
//! right_click_block: on HostSide::Client only, call `note_block_interaction(host, event.click.pos, now_ms)`;
//! entity interaction: `cancel_interaction()`. Neither callback should cancel vanilla interaction.
//! ContainerOpened/PlayerContainerOpen are SERVER hooks; MenuSlotChanged is a MenuPart callback,
//! not a global client subscription. Poll PlayerRef::container_menu / MenuRef::slot on the client.
//! Open over a menu with mod_screen_open_over_menu; never close the vanilla menu to show results.
//!
//! ConfigFiles is WorldOnly: every read/write stays inside a current client hook. No OS paths.
//! Java v1 record layout but distinguishes consent from legacy, automatically enabled files.

use std::cell::RefCell;
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};
use std::rc::Rc;
use std::time::{SystemTime, UNIX_EPOCH};

use mod_api::{
    ClientHost, ComponentId, ConfigFileError, ConfigFiles, ConfigPath, ItemResource, ItemStack,
    MenuRef, MenuSlotBacking, MenuSlotKind, Tag,
};

pub const SLOT_LIMIT: usize = 256;
pub const MAX_ITEMS: usize = 262144;
const KIT_LIMIT: usize = 32768;
pub const MAX_SOURCES: usize = 4096;
pub const QUERY_LIMIT: usize = 32768;
const MAX_TEXT: usize = 32768;
const MAX_BYTES: usize = mod_api::CONFIG_FILE_MAX as usize;
const MAGIC: i32 = 0x53504956;

pub type SharedInventoryIndex = Rc<RefCell<InventoryIndex>>;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum IndexError {
    Invalid(String),
    Io(ConfigFileError),
    Cancelled,
}
impl std::fmt::Display for IndexError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Invalid(s) => f.write_str(s),
            Self::Io(e) => e.fmt(f),
            Self::Cancelled => f.write_str("Inventory search cancelled"),
        }
    }
}
impl std::error::Error for IndexError {}
impl From<ConfigFileError> for IndexError {
    fn from(e: ConfigFileError) -> Self {
        Self::Io(e)
    }
}
fn invalid(s: &str) -> IndexError {
    IndexError::Invalid(s.into())
}
fn check(ok: bool, s: &str) -> Result<(), IndexError> {
    if ok { Ok(()) } else { Err(invalid(s)) }
}
fn text(s: &str) -> Result<(), IndexError> {
    check(
        s.encode_utf16().count() <= MAX_TEXT,
        "Inventory field exceeds 32768 UTF-16 units",
    )
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IndexedInventoryItem {
    pub slot: u32,
    pub id: String,
    pub name: String,
    pub count: u32,
    pub max_damage: u32,
    pub damage: u32,
    pub enchantments: Vec<String>,
    pub components: Vec<String>,
    /// Count-independent codec SNBT, or a framed component signature for network-only data.
    /// Never parse a variant into a give action.
    /// `unavailable:` variants are deliberately excluded from equality-based matching.
    pub variant: String,
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InventorySource {
    pub key: String,
    pub name: String,
    pub dimension: String,
    pub position: Option<[i32; 3]>,
    pub observed_at: i64,
    pub items: Vec<IndexedInventoryItem>,
    pub live: bool,
}
impl InventorySource {
    pub fn block_id(&self) -> Option<&str> {
        let p = self.position?;
        let parts: Vec<_> = self.key.split('|').collect();
        (parts.len() == 6
            && parts[0] == "block"
            && parts[1] == self.dimension
            && (0..3).all(|i| parts[i + 2].parse::<i32>().ok() == Some(p[i]))
            && mod_api::Identifier::parse(parts[5]).is_ok())
        .then(|| parts[5])
    }
}
fn same_location(a: &InventorySource, b: &InventorySource) -> bool {
    a.block_id().is_some()
        && b.block_id().is_some()
        && a.dimension == b.dimension
        && a.position == b.position
}
pub fn slot_matches(a: &IndexedInventoryItem, b: &IndexedInventoryItem) -> bool {
    a.id == b.id && a.variant == b.variant && !a.variant.starts_with("unavailable:")
}
fn validate(source: &InventorySource) -> Result<(), IndexError> {
    for s in [&source.key, &source.name, &source.dimension] {
        text(s)?;
        check(
            !s.trim().is_empty(),
            "Source key, name and dimension must not be blank",
        )?;
    }
    check(
        source.observed_at >= 0,
        "Negative inventory observation time",
    )?;
    check(
        source.items.len() <= SLOT_LIMIT,
        "Inventory source exceeds 256 slots",
    )?;
    check(
        source.key != "player",
        "Player inventory cannot be persisted",
    )?;
    if source.key.starts_with("block|") {
        check(
            source.block_id().is_some(),
            "Container ID does not match location",
        )?;
    }
    let mut slots = HashSet::new();
    for it in &source.items {
        check(
            it.slot <= i32::MAX as u32 && slots.insert(it.slot),
            "Inventory slots must be nonnegative and unique",
        )?;
        validate_item(it)?;
    }
    Ok(())
}
fn validate_item(it: &IndexedInventoryItem) -> Result<(), IndexError> {
    check(
        mod_api::Identifier::parse(&it.id).is_ok() && !it.name.trim().is_empty(),
        "Invalid inventory item ID or blank name",
    )?;
    check(
        (1..=99).contains(&it.count),
        "Inventory count must be within 1..99",
    )?;
    check(
        it.max_damage <= i32::MAX as u32 && it.damage <= it.max_damage,
        "Invalid inventory damage",
    )?;
    check(
        it.enchantments.len() <= 256 && it.components.len() <= 256,
        "Too many inventory metadata fields",
    )?;
    for s in [&it.id, &it.name, &it.variant]
        .into_iter()
        .chain(it.enchantments.iter())
        .chain(it.components.iter())
    {
        text(s)?;
    }
    Ok(())
}

/// Collision-free reversible encoding; scope is an identity, never a caller-supplied path.
/// Folder identity, not world display name; dimension is deliberately absent.
fn world_path(scope: &str) -> Result<ConfigPath, IndexError> {
    check(
        !scope.trim().is_empty() && scope.len() <= 512 && !scope.chars().any(char::is_control),
        "Invalid world/server identity",
    )?;
    let mut path = String::from("spotlight/inventory-index");
    for chunk in scope.as_bytes().chunks(48) {
        path.push_str("/s");
        for byte in chunk {
            use std::fmt::Write;
            write!(path, "{byte:02x}").unwrap();
        }
    }
    Ok(ConfigPath::new(&(path + "/world.bin"))?)
}
fn host_scope(host: &dyn ClientHost) -> Option<String> {
    let server = host.client_session().client_server()?;
    if server.integrated_local {
        server
            .save_folder
            .filter(|s| !s.is_empty())
            .map(|s| format!("local:{s}"))
    } else {
        server
            .address
            .filter(|s| !s.is_empty())
            .map(|s| format!("server:{s}"))
    }
}

/// Commit before publish. A failed load never becomes an empty writable store.
pub struct InventoryIndexStore {
    path: ConfigPath,
    enabled: bool,
    sources: Vec<InventorySource>,
}
impl InventoryIndexStore {
    pub fn load(files: &dyn ConfigFiles, scope: &str) -> Result<Self, IndexError> {
        let path = world_path(scope)?;
        let (enabled, sources) = match files.read(&path) {
            Ok(bytes) => decode(&bytes)?,
            Err(ConfigFileError::NotFound) => (false, Vec::new()),
            Err(e) => return Err(e.into()),
        };
        Ok(Self {
            path,
            enabled,
            sources,
        })
    }
    pub fn sources(&self) -> &[InventorySource] {
        &self.sources
    }
    fn commit(
        &mut self,
        files: &dyn ConfigFiles,
        enabled: bool,
        sources: Vec<InventorySource>,
    ) -> Result<(), IndexError> {
        let bytes = encode(enabled, &sources)?;
        files.write(&self.path, &bytes)?;
        self.enabled = enabled;
        self.sources = sources;
        Ok(())
    }
    fn set_enabled(&mut self, files: &dyn ConfigFiles, enabled: bool) -> Result<(), IndexError> {
        if self.enabled != enabled {
            self.commit(files, enabled, self.sources.clone())?;
        }
        Ok(())
    }
    pub fn upsert(
        &mut self,
        files: &dyn ConfigFiles,
        mut source: InventorySource,
    ) -> Result<(), IndexError> {
        check(self.enabled, "Inventory recording is off")?;
        validate(&source)?;
        source.live = false;
        let mut next = self.sources.clone();
        next.retain(|old| old.key != source.key && !same_location(old, &source));
        next.push(source);
        self.commit(files, true, next)
    }
    pub fn clear(&mut self, files: &dyn ConfigFiles) -> Result<(), IndexError> {
        if self.sources.is_empty() {
            return Ok(());
        }
        self.commit(files, self.enabled, Vec::new())
    }
}

struct Writer(Vec<u8>);
impl Writer {
    fn bytes(&mut self, bytes: &[u8]) -> Result<(), IndexError> {
        check(
            bytes.len() <= MAX_BYTES.saturating_sub(self.0.len()),
            "Inventory cache exceeds ConfigFiles 4 MiB cap; previous data preserved",
        )?;
        self.0.extend_from_slice(bytes);
        Ok(())
    }
    fn int(&mut self, n: i32) -> Result<(), IndexError> {
        self.bytes(&n.to_be_bytes())
    }
    fn string(&mut self, s: &str) -> Result<(), IndexError> {
        text(s)?;
        self.int(s.encode_utf16().count() as i32)?;
        for c in s.encode_utf16() {
            self.bytes(&c.to_be_bytes())?;
        }
        Ok(())
    }
    fn strings(&mut self, ss: &[String]) -> Result<(), IndexError> {
        self.int(ss.len() as i32)?;
        for s in ss {
            self.string(s)?;
        }
        Ok(())
    }
}
fn encode(enabled: bool, sources: &[InventorySource]) -> Result<Vec<u8>, IndexError> {
    check(
        sources.len() <= MAX_SOURCES,
        "Invalid inventory source count",
    )?;
    let mut keys = HashSet::new();
    let mut total = 0;
    let mut w = Writer(Vec::new());
    w.int(MAGIC)?;
    w.int(2)?;
    w.bytes(&[u8::from(enabled)])?;
    w.int(sources.len() as i32)?;
    for s in sources {
        validate(s)?;
        check(keys.insert(&s.key), "Duplicate inventory source key")?;
        total += s.items.len();
        check(total <= MAX_ITEMS, "Too many indexed items")?;
        w.string(&s.key)?;
        w.string(&s.name)?;
        w.string(&s.dimension)?;
        for axis in 0..3 {
            w.bytes(&[u8::from(s.position.is_some())])?;
            if let Some(p) = s.position {
                w.int(p[axis])?;
            }
        }
        w.bytes(&s.observed_at.to_be_bytes())?;
        w.int(s.items.len() as i32)?;
        for it in &s.items {
            w.int(it.slot as i32)?;
            w.string(&it.id)?;
            w.string(&it.name)?;
            w.int(it.count as i32)?;
            w.int(it.max_damage as i32)?;
            w.int(it.damage as i32)?;
            w.strings(&it.enchantments)?;
            w.strings(&it.components)?;
            w.string(&it.variant)?;
        }
    }
    Ok(w.0)
}
struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8], IndexError> {
        check(n <= self.0.len(), "Truncated inventory cache")?;
        let (a, b) = self.0.split_at(n);
        self.0 = b;
        Ok(a)
    }
    fn int(&mut self) -> Result<i32, IndexError> {
        Ok(i32::from_be_bytes(self.take(4)?.try_into().unwrap()))
    }
    fn count(&mut self, max: usize) -> Result<usize, IndexError> {
        let n = self.int()?;
        check(n >= 0 && n as usize <= max, "Invalid inventory count")?;
        Ok(n as usize)
    }
    fn flag(&mut self) -> Result<bool, IndexError> {
        let b = self.take(1)?[0];
        check(b <= 1, "Invalid inventory boolean")?;
        Ok(b == 1)
    }
    fn string(&mut self) -> Result<String, IndexError> {
        let n = self.count(MAX_TEXT)?;
        let units: Vec<u16> = self
            .take(n * 2)?
            .chunks_exact(2)
            .map(|b| u16::from_be_bytes([b[0], b[1]]))
            .collect();
        String::from_utf16(&units).map_err(|_| invalid("Invalid UTF-16 in inventory cache"))
    }
    fn strings(&mut self) -> Result<Vec<String>, IndexError> {
        let n = self.count(256)?;
        (0..n).map(|_| self.string()).collect()
    }
}
fn decode(bytes: &[u8]) -> Result<(bool, Vec<InventorySource>), IndexError> {
    check(bytes.len() <= MAX_BYTES, "Oversized inventory cache")?;
    let mut r = Reader(bytes);
    check(r.int()? == MAGIC, "Invalid inventory cache header")?;
    let version = r.int()?;
    check(
        matches!(version, 1 | 2),
        "Unsupported inventory cache version",
    )?;
    // A v1 true flag was set automatically, not evidence of user consent.
    let enabled = r.flag()? && version == 2;
    let count = r.count(MAX_SOURCES)?;
    let mut sources = Vec::new();
    let mut keys = HashSet::new();
    let mut total = 0;
    for _ in 0..count {
        let key = r.string()?;
        let name = r.string()?;
        let dimension = r.string()?;
        let mut p = [0; 3];
        let mut flags = 0;
        for axis in &mut p {
            if r.flag()? {
                *axis = r.int()?;
                flags += 1;
            }
        }
        check(flags == 0 || flags == 3, "Partial container coordinates")?;
        let observed_at = i64::from_be_bytes(r.take(8)?.try_into().unwrap());
        let n = r.count(SLOT_LIMIT)?;
        total += n;
        check(total <= MAX_ITEMS, "Too many indexed items")?;
        let mut items = Vec::new();
        for _ in 0..n {
            items.push(IndexedInventoryItem {
                slot: r.count(i32::MAX as usize)? as u32,
                id: r.string()?,
                name: r.string()?,
                count: r.count(99)? as u32,
                max_damage: r.count(i32::MAX as usize)? as u32,
                damage: r.count(i32::MAX as usize)? as u32,
                enchantments: r.strings()?,
                components: r.strings()?,
                variant: r.string()?,
            });
        }
        let s = InventorySource {
            key,
            name,
            dimension,
            position: (flags == 3).then_some(p),
            observed_at,
            items,
            live: false,
        };
        validate(&s)?;
        check(keys.insert(s.key.clone()), "Duplicate inventory source key")?;
        sources.push(s);
    }
    check(r.0.is_empty(), "Trailing inventory cache data")?;
    Ok((enabled, sources))
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum SearchSort {
    #[default]
    Relevance,
    Name,
    Quantity,
    Recent,
    Distance,
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InventorySearchHit {
    pub source: usize,
    pub item: usize,
    pub score: i32,
}
#[derive(Debug)]
enum Filter {
    Number(bool, &'static str, i64),
    Metadata(bool, String),
    LowDurability,
}
#[derive(Debug)]
struct Query {
    words: Vec<String>,
    filters: Vec<Filter>,
    duplicates: bool,
}
impl Query {
    fn parse(query: &str) -> Result<Self, IndexError> {
        check(
            query.encode_utf16().count() <= QUERY_LIMIT
                && !query.chars().any(|c| c.is_control() && !c.is_whitespace()),
            "Invalid or oversized inventory query",
        )?;
        let mut out = Self {
            words: Vec::new(),
            filters: Vec::new(),
            duplicates: false,
        };
        for token in query.split_whitespace() {
            let (prefix, value) = token.split_once(':').unwrap_or(("", ""));
            match prefix.to_ascii_lowercase().as_str() {
                "qty" | "durability" => {
                    let (op, digits) = [">=", "<=", ">", "<", "="]
                        .into_iter()
                        .find_map(|op| value.strip_prefix(op).map(|v| (op, v)))
                        .unwrap_or(("=", value));
                    check(
                        !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()),
                        "Invalid numeric filter; use qty:>=1 or durability:<10",
                    )?;
                    let n = digits.parse::<i64>().map_err(|_| {
                        invalid(
                            "Numeric filter overflow; use a nonnegative integer within Long range",
                        )
                    })?;
                    out.filters.push(Filter::Number(
                        prefix.eq_ignore_ascii_case("durability"),
                        op,
                        n,
                    ));
                }
                "ench" | "component" => {
                    check(
                        !value.is_empty(),
                        "Empty metadata filter; use ench:substring or component:substring",
                    )?;
                    out.filters.push(Filter::Metadata(
                        prefix.eq_ignore_ascii_case("ench"),
                        value.to_lowercase(),
                    ));
                }
                "is" => match value.to_ascii_lowercase().as_str() {
                    "duplicate" => out.duplicates = true,
                    "low_durability" => out.filters.push(Filter::LowDurability),
                    _ => {
                        return Err(invalid(
                            "Unknown is filter; use is:duplicate or is:low_durability",
                        ));
                    }
                },
                _ => out.words.push(token.to_lowercase()),
            }
        }
        Ok(out)
    }
}
pub fn search(
    query: &str,
    sources: &[InventorySource],
    sort: SearchSort,
    origin: Option<(&str, [f64; 3])>,
    cancelled: impl Fn() -> bool,
) -> Result<Vec<InventorySearchHit>, IndexError> {
    let cancel = || {
        if cancelled() {
            Err(IndexError::Cancelled)
        } else {
            Ok(())
        }
    };
    cancel()?;
    let query = Query::parse(query)?;
    check(
        sources.len() <= MAX_SOURCES + 2
            && sources.iter().map(|s| s.items.len()).sum::<usize>() <= MAX_ITEMS + 2 * SLOT_LIMIT,
        "Search input exceeds inventory bounds",
    )?;
    let mut slots: HashMap<(&str, &str), HashSet<(&str, u32)>> = HashMap::new();
    if query.duplicates {
        for s in sources.iter().filter(|s| s.live) {
            for it in &s.items {
                cancel()?;
                if it.count > 0 && !it.variant.starts_with("unavailable:") {
                    slots
                        .entry((&it.id, &it.variant))
                        .or_default()
                        .insert((&s.key, it.slot));
                }
            }
        }
    }
    let mut hits = Vec::new();
    for (si, s) in sources.iter().enumerate() {
        for (ii, it) in s.items.iter().enumerate() {
            cancel()?;
            if it.count == 0 {
                continue;
            }
            if query.duplicates
                && (!s.live
                    || slots
                        .get(&(it.id.as_str(), it.variant.as_str()))
                        .is_none_or(|v| v.len() < 2))
            {
                continue;
            }
            let remaining = i64::from(it.max_damage.saturating_sub(it.damage));
            let mut matches = true;
            for f in &query.filters {
                cancel()?;
                let yes = match f {
                    Filter::Number(durability, op, n) => {
                        let actual = if *durability {
                            remaining
                        } else {
                            i64::from(it.count)
                        };
                        (!durability || it.max_damage > 0)
                            && match *op {
                                ">=" => actual >= *n,
                                "<=" => actual <= *n,
                                ">" => actual > *n,
                                "<" => actual < *n,
                                _ => actual == *n,
                            }
                    }
                    Filter::Metadata(ench, needle) => {
                        let mut found = false;
                        for value in if *ench {
                            &it.enchantments
                        } else {
                            &it.components
                        } {
                            cancel()?;
                            if value.to_lowercase().contains(needle) {
                                found = true;
                                break;
                            }
                        }
                        found
                    }
                    Filter::LowDurability => {
                        it.max_damage > 0 && remaining * 10 <= i64::from(it.max_damage)
                    }
                };
                if !yes {
                    matches = false;
                    break;
                }
            }
            if !matches {
                continue;
            }
            let mut score = 0i32;
            for word in &query.words {
                cancel()?;
                match crate::fuzzy::score_fields(word, &[&it.name, &it.id], &cancelled)
                    .map_err(|_| IndexError::Cancelled)?
                {
                    Some(n) => score = score.saturating_add(n),
                    None => {
                        matches = false;
                        break;
                    }
                }
            }
            if matches {
                hits.push(InventorySearchHit {
                    source: si,
                    item: ii,
                    score,
                });
            }
        }
    }
    cancel()?;
    let distance = |s: &InventorySource| -> f64 {
        match (origin, s.position) {
            (Some((dim, eye)), Some(p))
                if dim == s.dimension && eye.iter().all(|v| v.is_finite()) =>
            {
                (0..3)
                    .map(|i| (f64::from(p[i]) + 0.5 - eye[i]).powi(2))
                    .sum()
            }
            _ => f64::INFINITY,
        }
    };
    hits.sort_by(|a, b| {
        let (sa, sb) = (&sources[a.source], &sources[b.source]);
        let (ia, ib) = (&sa.items[a.item], &sb.items[b.item]);
        let order = match sort {
            SearchSort::Relevance => a.score.cmp(&b.score),
            SearchSort::Name => ia.name.cmp(&ib.name),
            SearchSort::Quantity => ib.count.cmp(&ia.count),
            SearchSort::Recent => sb.observed_at.cmp(&sa.observed_at),
            SearchSort::Distance => distance(sa).total_cmp(&distance(sb)),
        };
        order
            .then_with(|| a.source.cmp(&b.source))
            .then_with(|| a.item.cmp(&b.item))
    });
    cancel()?;
    Ok(hits)
}

/// Kit deficits match ID + exact variant, not merely the base item. Stacks split at 99.
pub fn missing(
    required: &[IndexedInventoryItem],
    available: &[IndexedInventoryItem],
) -> Result<Vec<IndexedInventoryItem>, IndexError> {
    check(
        required.len() <= KIT_LIMIT && available.len() <= KIT_LIMIT,
        "Kit inputs exceed 32768 items",
    )?;
    let mut remaining: BTreeMap<(&str, &str), u64> = BTreeMap::new();
    for it in available
        .iter()
        .filter(|it| !it.variant.starts_with("unavailable:"))
    {
        *remaining.entry((&it.id, &it.variant)).or_default() += u64::from(it.count);
    }
    let mut groups = Vec::<(&IndexedInventoryItem, u64)>::new();
    let mut positions = BTreeMap::new();
    for template in required {
        let index = *positions
            .entry((&template.id, &template.variant))
            .or_insert_with(|| {
                groups.push((template, 0));
                groups.len() - 1
            });
        groups[index].0 = template; // Kotlin associateBy keeps the final template for each variant.
        groups[index].1 += u64::from(template.count);
    }
    let mut out = Vec::new();
    for (template, needed) in groups {
        let present = remaining
            .get(&(template.id.as_str(), template.variant.as_str()))
            .copied()
            .unwrap_or(0);
        let mut deficit = needed.saturating_sub(present);
        check(
            deficit.div_ceil(99) <= KIT_LIMIT.saturating_sub(out.len()) as u64,
            "Kit deficit exceeds 32768 stacks of 99",
        )?;
        while deficit > 0 {
            let mut it = template.clone();
            it.count = deficit.min(99) as u32;
            deficit -= u64::from(it.count);
            out.push(it);
        }
    }
    Ok(out)
}

/// Iterative display: custom components cannot overflow the stack or allocate unbounded output.
/// JavaString's Debug representation is UTF-16 integers, not searchable localized text.
fn metadata_text(tag: &Tag) -> Result<String, IndexError> {
    use std::fmt::Write;
    struct Bounded(String);
    impl std::fmt::Write for Bounded {
        fn write_str(&mut self, s: &str) -> std::fmt::Result {
            if s.len() > (MAX_TEXT * 4).saturating_sub(self.0.len()) {
                return Err(std::fmt::Error);
            }
            self.0.push_str(s);
            Ok(())
        }
    }
    enum Part<'a> {
        Value(&'a Tag),
        Key(&'a [u16]),
        Text(&'static str),
    }
    let mut out = Bounded(String::new());
    let mut pending = vec![Part::Value(tag)];
    while let Some(part) = pending.pop() {
        let formatted = match part {
            Part::Text(s) => out.write_str(s),
            Part::Key(key) => write!(
                out,
                "{:?}:",
                String::from_utf16(key).map_err(|_| invalid("Invalid UTF-16 metadata key"))?
            ),
            Part::Value(value) => match value {
                Tag::String(s) => write!(
                    out,
                    "{:?}",
                    s.to_string()
                        .map_err(|_| invalid("Invalid UTF-16 metadata"))?
                ),
                Tag::Compound(map) => {
                    // Each child is rendered separately; no recursive Debug on compounds/lists.
                    out.write_char('{')
                        .map_err(|_| invalid("Inventory metadata too large"))?;
                    pending.push(Part::Text("}"));
                    for (index, (key, value)) in map.iter().enumerate().rev() {
                        if index + 1 < map.len() {
                            pending.push(Part::Text(","));
                        }
                        pending.push(Part::Value(value));
                        pending.push(Part::Key(&key.0));
                    }
                    Ok(())
                }
                Tag::List(values) => {
                    out.write_char('[')
                        .map_err(|_| invalid("Inventory metadata too large"))?;
                    pending.push(Part::Text("]"));
                    for (i, value) in values.iter().enumerate().rev() {
                        if i + 1 < values.len() {
                            pending.push(Part::Text(","));
                        }
                        pending.push(Part::Value(value));
                    }
                    Ok(())
                }
                _ => write!(out, "{value:?}"),
            },
        };
        formatted.map_err(|_| invalid("Inventory metadata too large"))?;
        check(pending.len() <= MAX_TEXT, "Inventory metadata too complex")?;
    }
    text(&out.0)?;
    Ok(out.0)
}

fn number(tag: Option<Tag>) -> u32 {
    match tag {
        Some(Tag::Int(n)) => n.try_into().unwrap_or(0),
        Some(Tag::Long(n)) => n.try_into().unwrap_or(0),
        _ => 0,
    }
}
fn indexed_item(
    host: &dyn ClientHost,
    slot: u32,
    stack: &ItemStack,
) -> Result<IndexedInventoryItem, IndexError> {
    let id = stack.item().id(host);
    let resource = ItemResource::of(stack);
    let get = |id: &str| ComponentId::new(id).and_then(|key| resource.value(host, &key));
    let max_damage = number(get("minecraft:max_damage"));
    let damage = number(get("minecraft:damage"));
    let encoded = host.item_to_snbt(resource.as_stack());
    let mut ids: BTreeSet<String> = host
        .registry_entries("minecraft:data_component_type")
        .unwrap_or_default()
        .iter()
        .map(ToString::to_string)
        .collect();
    // Registries can be unavailable on the client; still index known effective defaults.
    ids.extend(
        [
            "minecraft:damage",
            "minecraft:max_damage",
            "minecraft:max_stack_size",
            "minecraft:enchantments",
            "minecraft:stored_enchantments",
        ]
        .map(str::to_owned),
    );
    if let Some(patch) = stack.components() {
        for key in patch.as_nbt().keys() {
            let id = key
                .to_string()
                .map_err(|_| invalid("Invalid UTF-16 component ID"))?;
            let key = id.strip_prefix('!').unwrap_or(&id);
            check(ComponentId::new(key).is_some(), "Invalid component ID")?;
            ids.insert(key.to_owned());
        }
    }
    let mut components = Vec::new();
    let mut units = 0;
    for id in ids {
        if let Some(value) = get(&id) {
            let field = format!("{id}={}", metadata_text(&value)?);
            text(&field)?;
            units += field.encode_utf16().count() + 1;
            check(
                units <= 65537 && components.len() < 256,
                "Inventory component budget exceeded",
            )?;
            components.push(field);
        }
    }
    let variant = match encoded {
        Some(snbt) => snbt,
        None => {
            // The SDK's text codec can refuse network-only components. Keep typed patch
            // values, removal markers and explicit damage; no quantity or debug stack IDs.
            let patch = stack
                .components()
                .ok_or_else(|| invalid("Item codec metadata unavailable"))?;
            let mut value = format!("patch:{:?}:", stack.damage_component());
            for (key, tag) in patch.as_nbt() {
                let key = key
                    .to_string()
                    .map_err(|_| invalid("Invalid component ID"))?;
                let field = metadata_text(tag)?;
                value.push_str(&format!("{}:{key}{}:{field}", key.len(), field.len()));
                check(value.len() <= MAX_TEXT * 4, "Inventory variant too large")?;
            }
            value
        }
    };
    let mut enchantments = Vec::new();
    for id in ["minecraft:enchantments", "minecraft:stored_enchantments"] {
        if let Some(Tag::Compound(levels)) = get(id) {
            let levels = levels
                .iter()
                .find(|(k, _)| k.to_string().ok().as_deref() == Some("levels"))
                .and_then(|(_, v)| {
                    if let Tag::Compound(m) = v {
                        Some(m)
                    } else {
                        None
                    }
                })
                .unwrap_or(&levels);
            for (id, level) in levels {
                check(enchantments.len() < 256, "Too many enchantments")?;
                let id = id
                    .to_string()
                    .map_err(|_| invalid("Invalid UTF-16 enchantment ID"))?;
                enchantments.push(format!("{id} {}", metadata_text(level)?));
            }
        }
    }
    let name = host
        .hover_name_text(stack)
        .ok()
        .and_then(|t| host.text_string(&t).ok())
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| id.clone());
    let it = IndexedInventoryItem {
        slot,
        id,
        name,
        count: stack.count(),
        max_damage,
        damage,
        enchantments,
        components,
        variant,
    };
    validate_item(&it)?;
    Ok(it)
}
fn snapshot(
    host: &dyn ClientHost,
    raw: &[(u32, ItemStack)],
    warning: &mut Option<String>,
) -> Vec<IndexedInventoryItem> {
    raw.iter()
        .map(|(slot, stack)| {
            indexed_item(host, *slot, stack).unwrap_or_else(|e| {
                *warning = Some(format!("Basic ID/count search only for slot {slot}: {e}"));
                let id = stack.item().id(host);
                IndexedInventoryItem {
                    slot: *slot,
                    name: id.clone(),
                    count: stack.count().clamp(1, 99),
                    max_damage: 0,
                    damage: 0,
                    enchantments: Vec::new(),
                    components: Vec::new(),
                    variant: format!("unavailable:{slot}:{id}"),
                    id,
                }
            })
        })
        .collect()
}

pub fn container_compatible(block: &str, menu: &str) -> bool {
    match block {
        "minecraft:chest" | "minecraft:trapped_chest" => {
            matches!(menu, "minecraft:generic_9x3" | "minecraft:generic_9x6")
        }
        "minecraft:barrel" | "minecraft:ender_chest" => menu == "minecraft:generic_9x3",
        "minecraft:hopper" => menu == "minecraft:hopper",
        "minecraft:dropper" | "minecraft:dispenser" => menu == "minecraft:generic_3x3",
        "minecraft:furnace" => menu == "minecraft:furnace",
        "minecraft:blast_furnace" => menu == "minecraft:blast_furnace",
        "minecraft:smoker" => menu == "minecraft:smoker",
        "minecraft:brewing_stand" => menu == "minecraft:brewing_stand",
        _ => {
            block
                .strip_prefix("minecraft:")
                .is_some_and(|s| s == "shulker_box" || s.ends_with("_shulker_box"))
                && menu == "minecraft:shulker_box"
        }
    }
}
fn loaded_state(host: &dyn ClientHost, p: [i32; 3]) -> Option<String> {
    let level = host.local_player()?.level(host)?;
    if !level.is_loaded(host, p) {
        return None;
    }
    host.block_state_string(level.block_state(host, p)?)
}
fn property<'a>(state: &'a str, key: &str) -> Option<&'a str> {
    state
        .split_once('[')?
        .1
        .strip_suffix(']')?
        .split(',')
        .find_map(|part| {
            part.split_once('=')
                .filter(|(k, _)| *k == key)
                .map(|(_, v)| v)
        })
}
fn block_id(state: &str) -> &str {
    state.split('[').next().unwrap_or(state)
}
fn target(host: &dyn ClientHost, p: [i32; 3], menu: &str) -> Option<([i32; 3], String)> {
    let eye = host.local_player()?.entity().position(host)?;
    if !eye.iter().all(|n| n.is_finite())
        || (0..3)
            .map(|i| (eye[i] - f64::from(p[i]) - 0.5).powi(2))
            .sum::<f64>()
            > 100.0
    {
        return None;
    }
    let state = loaded_state(host, p)?;
    let id = block_id(&state);
    if !container_compatible(id, menu) {
        return None;
    }
    let mut origin = p;
    if matches!(id, "minecraft:chest" | "minecraft:trapped_chest")
        && property(&state, "type") != Some("single")
    {
        let facing = property(&state, "facing")?;
        let (dx, dz) = match facing {
            "north" => (1, 0),
            "south" => (-1, 0),
            "east" => (0, 1),
            "west" => (0, -1),
            _ => return None,
        };
        let side = match property(&state, "type")? {
            "left" => 1,
            "right" => -1,
            _ => return None,
        };
        let partner = [
            p[0].checked_add(dx * side)?,
            p[1],
            p[2].checked_add(dz * side)?,
        ];
        let other = loaded_state(host, partner)?;
        let opposite = if side == 1 { "right" } else { "left" };
        if block_id(&other) != id
            || property(&other, "facing") != Some(facing)
            || property(&other, "type") != Some(opposite)
        {
            return None;
        }
        origin = p.min(partner);
    }
    Some((origin, id.into()))
}

struct OpenMenu {
    menu: MenuRef,
    source: InventorySource,
    raw: Option<Vec<(u32, ItemStack)>>,
}
struct Interaction {
    scope: String,
    dimension: String,
    position: [i32; 3],
    at: i64,
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OpenRequest {
    pub epoch: u64,
    pub revision: u64,
    pub source: String,
    pub item: IndexedInventoryItem,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LiveSource {
    Player,
    Container(MenuRef),
}

pub struct InventoryIndex {
    scope: Option<String>,
    level: Option<mod_api::WorldEpoch>,
    dimension: String,
    store: Option<InventoryIndexStore>,
    live: Vec<InventorySource>,
    open: Option<OpenMenu>,
    retired_menu: Option<MenuRef>,
    pending: Option<Interaction>,
    history_change: Option<bool>,
    suppressed: Option<MenuRef>,
    player_raw: Option<Vec<(u32, ItemStack)>>,
    failed: bool,
    status: Option<String>,
    revision: u64,
    epoch: u64,
    nonce: u128,
    serial: u64,
}
impl Default for InventoryIndex {
    fn default() -> Self {
        Self {
            scope: None,
            level: None,
            dimension: String::new(),
            store: None,
            live: Vec::new(),
            open: None,
            retired_menu: None,
            pending: None,
            history_change: None,
            suppressed: None,
            player_raw: None,
            failed: false,
            status: None,
            revision: 0,
            epoch: 0,
            nonce: SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .as_nanos(),
            serial: 0,
        }
    }
}
impl InventoryIndex {
    pub fn shared() -> SharedInventoryIndex {
        Rc::new(RefCell::new(Self::default()))
    }
    pub fn revision(&self) -> u64 {
        self.revision
    }
    pub fn epoch(&self) -> u64 {
        self.epoch
    }
    pub fn status(&self) -> Option<&str> {
        self.status.as_deref()
    }
    pub fn sources(&self) -> Vec<InventorySource> {
        let mut all = self.live.clone();
        if let Some(store) = &self.store {
            all.extend(
                store
                    .sources
                    .iter()
                    .filter(|s| {
                        !self
                            .live
                            .iter()
                            .any(|l| l.key == s.key || same_location(l, s))
                    })
                    .cloned(),
            );
        }
        all
    }
    pub fn disconnect(&mut self) {
        self.scope = None;
        self.level = None;
        self.dimension.clear();
        self.store = None;
        self.history_change = None;
        self.failed = false;
        self.status = None;
        self.clear_live();
        self.epoch = self.epoch.wrapping_add(1);
        self.revision = self.revision.wrapping_add(1);
    }
    fn clear_live(&mut self) {
        self.live.clear();
        // A dimension change can precede removal of the old container screen.
        if let Some(open) = self.open.take() {
            self.retired_menu = Some(open.menu);
        }
        self.pending = None;
        self.suppressed = None;
        self.player_raw = None;
    }
    pub fn history_enabled(&self) -> bool {
        !self.failed && self.store.as_ref().is_some_and(|s| s.enabled)
    }
    /// Apply only after the next client hook has established the same world. Disconnect
    /// discards pending choices; a disable must precede that tick's container writes.
    pub fn request_history(&mut self, epoch: u64, enabled: bool) -> Result<(), IndexError> {
        check(epoch == self.epoch, "World changed; confirm again")?;
        check(
            !self.failed && self.store.is_some(),
            "Inventory cache unavailable; reconnect first",
        )?;
        self.history_change = Some(enabled);
        Ok(())
    }
    fn enter_world(
        &mut self,
        files: &dyn ConfigFiles,
        scope: &str,
        dimension: &str,
    ) -> Result<(), IndexError> {
        if self.scope.as_deref() != Some(scope) {
            self.disconnect();
            self.scope = Some(scope.to_owned());
            match InventoryIndexStore::load(files, scope) {
                Ok(store) => self.store = Some(store),
                Err(e) => {
                    self.failed = true;
                    self.status = Some(format!(
                        "Inventory cache unavailable: {e}; preserved; live search only"
                    ));
                }
            }
        }
        if self.dimension != dimension {
            self.clear_live();
            self.dimension = dimension.to_owned();
            self.revision = self.revision.wrapping_add(1);
        }
        if let Some(enabled) = self.history_change.take() {
            let store = self
                .store
                .as_mut()
                .ok_or_else(|| invalid("Inventory cache unavailable"))?;
            self.revision = self.revision.wrapping_add(1);
            if let Err(error) = store.set_enabled(files, enabled) {
                self.failed = true;
                self.status = Some(format!(
                    "History setting not saved: {error}; paused until reconnect"
                ));
            } else {
                self.suppressed = None;
            }
        }
        Ok(())
    }
    pub fn cancel_interaction(&mut self) {
        self.pending = None;
    }
    pub fn note_block_interaction(&mut self, host: &dyn ClientHost, position: [i32; 3], now: i64) {
        let _ = self.tick(host, now);
        self.pending = host_scope(host)
            .zip(host.local_player().and_then(|p| p.dimension(host)))
            .map(|(scope, dim)| Interaction {
                scope,
                dimension: dim.to_string(),
                position,
                at: now,
            });
    }
    pub fn tick(&mut self, host: &dyn ClientHost, now: i64) -> Result<(), IndexError> {
        let result = self.capture(host, now);
        if let Err(e) = &result {
            // A failed read is neither an empty container nor evidence that old live slots still exist.
            let status = format!("Inventory update unavailable: {e}; previous cache preserved");
            let changed = !self.live.is_empty() || self.status.as_deref() != Some(&status);
            self.live.clear();
            self.player_raw = None;
            self.pending = None;
            if let Some(open) = &mut self.open {
                open.raw = None;
            }
            self.status = Some(status);
            if changed {
                self.revision = self.revision.wrapping_add(1);
            }
        }
        result
    }
    fn retain_menu(&mut self, current: Option<MenuRef>) {
        if self.retired_menu != current {
            self.retired_menu = None;
        }
        if self.open.as_ref().is_some_and(|o| Some(o.menu) != current) {
            self.open = None;
            self.suppressed = None;
            // Reopening the same block can preserve coordinates, contents and timestamp.
            self.revision = self.revision.wrapping_add(1);
        }
    }
    fn capture(&mut self, host: &dyn ClientHost, now: i64) -> Result<(), IndexError> {
        check(now >= 0, "Negative inventory clock")?;
        let Some(player) = host.local_player() else {
            if self.level.is_some() || self.scope.is_some() {
                self.disconnect();
            }
            return Ok(());
        };
        let scope = host_scope(host);
        let Some(dimension) = player.dimension(host) else {
            self.disconnect();
            return Err(invalid("Dimension unavailable"));
        };
        let dimension = dimension.to_string();
        let level = player.entity().epoch();
        if self.level.is_some_and(|old| old != level) && self.dimension == dimension {
            self.disconnect();
        }
        if let Some(scope) = &scope {
            self.enter_world(host.config_files(), scope, &dimension)?;
        } else if self.scope.is_some() || self.level != Some(level) || self.dimension != dimension {
            self.disconnect();
            self.dimension = dimension.clone();
            self.failed = true;
            self.status = Some("No world/server identity; live search only".into());
        }
        self.level = Some(level);
        let mut warning = None;
        let mut live = Vec::new();
        if let Some(slots) = host.local_inventory() {
            check(
                slots.len() <= SLOT_LIMIT,
                "Player inventory exceeds slot bound",
            )?;
            let raw: Vec<_> = slots
                .into_iter()
                .enumerate()
                .filter_map(|(i, s)| s.map(|s| (i as u32, s)))
                .collect();
            if self.player_raw.as_ref() == Some(&raw) {
                if let Some(old) = self.live.iter().find(|s| s.key == "player") {
                    live.push(old.clone());
                }
            } else {
                live.push(InventorySource {
                    key: "player".into(),
                    name: "Player inventory".into(),
                    dimension: dimension.clone(),
                    position: None,
                    observed_at: now,
                    items: snapshot(host, &raw, &mut warning),
                    live: true,
                });
                self.player_raw = Some(raw);
            }
        } else {
            self.player_raw = None;
            warning = Some("Player inventory unavailable; no empty snapshot inferred".into());
        }
        let current = player.container_menu(host);
        self.retain_menu(current);
        if self.open.is_none() && current != self.retired_menu {
            if let Some(menu) = host.screen_menu().filter(|m| Some(*m) == current) {
                let screen = host.replaced_screen().or_else(|| host.current_screen());
                // A generic chest can also use the inventory screen. The registry menu
                // type distinguishes it from the player's untyped inventory menu.
                if let Some(kind) = menu.kind(host)
                    && screen.as_ref().is_some_and(|s| {
                        !matches!(s.id.as_str(), "creative" | "creative_inventory")
                            && (kind.is_some() || s.id != "inventory")
                    })
                    && menu.inventory_type(host).as_deref() != Some("inventory")
                {
                    let location = self
                        .pending
                        .take()
                        .filter(|p| {
                            Some(&p.scope) == scope.as_ref()
                                && p.dimension == dimension
                                && now
                                    .checked_sub(p.at)
                                    .is_some_and(|age| (0..=2000).contains(&age))
                        })
                        .and_then(|p| kind.as_deref().and_then(|k| target(host, p.position, k)));
                    self.serial = self.serial.wrapping_add(1);
                    let (key, position) = match location {
                        Some((p, id)) => (
                            format!("block|{dimension}|{}|{}|{}|{id}", p[0], p[1], p[2]),
                            Some(p),
                        ),
                        None => (format!("opened:{}:{}", self.nonce, self.serial), None),
                    };
                    self.open = Some(OpenMenu {
                        menu,
                        raw: None,
                        source: InventorySource {
                            key,
                            name: host
                                .screen_title()
                                .filter(|s| !s.trim().is_empty())
                                .unwrap_or_else(|| "Opened container".into()),
                            dimension: dimension.clone(),
                            position,
                            observed_at: now,
                            items: Vec::new(),
                            live: true,
                        },
                    });
                }
            }
        }
        if let Some(open) = &mut self.open {
            // Player backing is authoritative when available. Roles provide a second exclusion,
            // not a guess that the last 36 menu slots must be the player's inventory.
            let before = open.menu.state_id(host);
            let count = open
                .menu
                .slot_count(host)
                .ok_or_else(|| invalid("Container menu unavailable"))?;
            check(count <= 4096, "Menu exceeds read bound")?;
            let kinds = open.menu.slot_kinds(host);
            check(
                kinds.as_ref().is_none_or(|k| k.len() == count),
                "Inconsistent menu slot roles",
            )?;
            let mut raw = Vec::new();
            let mut visited = 0;
            for slot in 0..count {
                if matches!(
                    open.menu.slot_backing(host, slot),
                    Some(MenuSlotBacking::Player(_))
                ) || kinds
                    .as_ref()
                    .is_some_and(|k| matches!(k[slot], MenuSlotKind::Player(_)))
                {
                    continue;
                }
                visited += 1;
                check(
                    visited <= SLOT_LIMIT,
                    "Container exceeds 256 non-player slots; snapshot refused",
                )?;
                if let Some(stack) = open
                    .menu
                    .slot(host, slot)
                    .ok_or_else(|| invalid("Container slot unavailable; snapshot refused"))?
                {
                    raw.push((slot as u32, stack));
                }
            }
            check(
                visited > 0
                    && before.is_some()
                    && before == open.menu.state_id(host)
                    && player.container_menu(host) == Some(open.menu),
                "Menu changed during capture",
            )?;
            if open.raw.as_ref() != Some(&raw) {
                open.source.items = snapshot(host, &raw, &mut warning);
                open.source.observed_at = now;
                open.raw = Some(raw);
            }
            let source = open.source.clone();
            if !self.failed
                && self.suppressed != Some(open.menu)
                && let Some(store) = &mut self.store
                && store.enabled
            {
                let saved = store.sources.iter().find(|s| s.key == source.key);
                let changed = saved.is_none_or(|s| {
                    s.items != source.items
                        || s.name != source.name
                        || s.dimension != source.dimension
                        || s.position != source.position
                });
                if changed {
                    if let Err(e) = store.upsert(host.config_files(), source.clone()) {
                        self.failed = true;
                        self.status = Some(format!(
                            "Inventory cache save failed: {e}; reconnect to retry; previous data preserved"
                        ));
                    }
                    self.revision = self.revision.wrapping_add(1);
                }
            }
            live.push(source);
        }
        if live != self.live {
            self.live = live;
            self.revision = self.revision.wrapping_add(1);
        }
        if warning.is_none()
            && self
                .live
                .iter()
                .flat_map(|s| &s.items)
                .any(|it| it.variant.starts_with("unavailable:"))
        {
            warning = Some("Some slots have unavailable metadata; basic search only".into());
        }
        if !self.failed && self.status != warning {
            self.status = warning;
            self.revision = self.revision.wrapping_add(1);
        }
        Ok(())
    }
    /// Explicit UI confirmation required. Keeps live sources, suppresses the currently open menu
    /// until it is closed/reopened, clears only this world (all dimensions).
    pub fn clear_remembered(&mut self, files: &dyn ConfigFiles) -> Result<(), IndexError> {
        let store = self
            .store
            .as_mut()
            .ok_or_else(|| invalid("Cache did not load; refusing to overwrite unreadable data"))?;
        // A failed disable must not silently resume writes when clearing is retried.
        if self.failed {
            store.commit(files, false, Vec::new())?;
        } else {
            store.clear(files)?;
        }
        self.failed = false;
        self.suppressed = self.open.as_ref().map(|o| o.menu);
        self.status = Some(if store.enabled {
            "Remembered inventories cleared across all dimensions; reopen containers to remember again"
        } else {
            "Remembered inventories cleared across all dimensions; recording remains off"
        }.into());
        self.epoch = self.epoch.wrapping_add(1);
        self.revision = self.revision.wrapping_add(1);
        Ok(())
    }
    fn selected_source(&self, request: &OpenRequest) -> Result<&InventorySource, IndexError> {
        check(
            request.epoch == self.epoch && request.revision == self.revision,
            "Inventory or container changed; search again",
        )?;
        self.live
            .iter()
            .find(|s| {
                s.live
                    && s.key == request.source
                    && s.dimension == self.dimension
                    && s.items.iter().any(|it| {
                        it.slot == request.item.slot
                            && it.count == request.item.count
                            && slot_matches(it, &request.item)
                    })
            })
            .ok_or_else(|| invalid("Source or slot is stale; only live inventories can be opened"))
    }
    /// Read-only validation. Coordinator may open the PLAYER inventory or reveal the SAME live
    /// menu under its overlay. Never interact with a remembered block, send clicks, or move items.
    pub fn resolve_open(
        &self,
        host: &dyn ClientHost,
        request: &OpenRequest,
    ) -> Result<LiveSource, IndexError> {
        check(
            host_scope(host) == self.scope,
            "Source belongs to an old world/session",
        )?;
        let player = host
            .local_player()
            .ok_or_else(|| invalid("Join a world first"))?;
        check(
            Some(player.entity().epoch()) == self.level
                && player.dimension(host).map(|d| d.to_string()).as_deref()
                    == Some(&self.dimension),
            "Source is in another dimension",
        )?;
        let source = self.selected_source(request)?;
        let raw = if source.key == "player" {
            host.local_inventory()
                .and_then(|ss| ss.get(request.item.slot as usize).cloned().flatten())
        } else {
            let open = self
                .open
                .as_ref()
                .ok_or_else(|| invalid("Container is no longer open"))?;
            check(
                open.source.key == source.key
                    && open.source.dimension == self.dimension
                    && player.container_menu(host) == Some(open.menu)
                    && host
                        .screen_menu()
                        .map_or_else(|| host.replaced_screen().is_some(), |m| m == open.menu)
                    && open.menu.state_id(host).is_some()
                    && !matches!(
                        open.menu.slot_backing(host, request.item.slot as usize),
                        Some(MenuSlotBacking::Player(_))
                    ),
                "Container menu is stale",
            )?;
            open.menu.slot(host, request.item.slot as usize).flatten()
        }
        .ok_or_else(|| invalid("Selected slot is unavailable or empty"))?;
        let observed = if source.key == "player" {
            self.player_raw.as_ref()
        } else {
            self.open.as_ref().and_then(|o| o.raw.as_ref())
        };
        check(
            observed.is_some_and(|slots| {
                slots
                    .iter()
                    .any(|(slot, it)| *slot == request.item.slot && it == &raw)
            }),
            "Selected stack or components changed; search again",
        )?;
        let current = indexed_item(host, request.item.slot, &raw)?;
        check(
            slot_matches(&request.item, &current) && request.item.count == current.count,
            "Selected slot changed; search again",
        )?;
        Ok(if source.key == "player" {
            LiveSource::Player
        } else {
            LiveSource::Container(self.open.as_ref().unwrap().menu)
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::{Cell, RefCell};
    #[derive(Default)]
    struct Files {
        bytes: RefCell<BTreeMap<String, Vec<u8>>>,
        fail: Cell<bool>,
    }
    impl ConfigFiles for Files {
        fn read(&self, p: &ConfigPath) -> Result<Vec<u8>, ConfigFileError> {
            self.bytes
                .borrow()
                .get(p.as_str())
                .cloned()
                .ok_or(ConfigFileError::NotFound)
        }
        fn write(&self, p: &ConfigPath, b: &[u8]) -> Result<(), ConfigFileError> {
            if self.fail.get() {
                return Err(ConfigFileError::Io("injected".into()));
            }
            self.bytes
                .borrow_mut()
                .insert(p.as_str().into(), b.to_vec());
            Ok(())
        }
        fn list(
            &self,
            _: &ConfigPath,
            _: Option<&str>,
            _: u32,
        ) -> Result<Vec<mod_api::ConfigEntry>, ConfigFileError> {
            Ok(Vec::new())
        }
        fn stat(&self, _: &ConfigPath) -> Result<Option<mod_api::ConfigStat>, ConfigFileError> {
            Ok(None)
        }
        fn delete(&self, p: &ConfigPath) -> Result<(), ConfigFileError> {
            self.bytes.borrow_mut().remove(p.as_str());
            Ok(())
        }
    }
    fn item(slot: u32, count: u32) -> IndexedInventoryItem {
        IndexedInventoryItem {
            slot,
            id: "minecraft:diamond_sword".into(),
            name: "Diamond Sword 鑽石 劍".into(),
            count,
            max_damage: 100,
            damage: 90,
            enchantments: vec!["minecraft:sharpness V".into()],
            components: vec!["minecraft:custom_name=寶劍".into()],
            variant: "exact\0variant".into(),
        }
    }
    fn source(key: &str) -> InventorySource {
        InventorySource {
            key: key.into(),
            name: "Chest".into(),
            dimension: "minecraft:overworld".into(),
            position: Some([1, -64, 3]),
            observed_at: 1234,
            items: vec![item(0, 2), item(1, 3)],
            live: true,
        }
    }
    #[test]
    fn inventory_search_java_filters_duplicates_unicode_sort_cancellation() {
        let mut stale = source("stale");
        stale.live = false;
        let mut named = source("named");
        named.items = vec![item(4, 1)];
        named.items[0].variant = "named".into();
        let sources = vec![source("live"), stale, named];
        let find = |q| search(q, &sources, SearchSort::Relevance, None, || false).unwrap();
        assert_eq!(find("dimaond sword").len(), 5);
        assert_eq!(find("鑽石\u{3000}劍").len(), 5);
        assert_eq!(find("sword qty:>=3 ench:SHARP component:寶劍").len(), 2);
        assert_eq!(find("is:duplicate").len(), 2);
        assert_eq!(find("is:duplicate qty:>=3")[0].item, 1);
        assert_eq!(find("durability:<11 is:low_durability").len(), 5);
        assert!(find("durability:<10").is_empty());
        assert!(find("qty:>=9223372036854775807").is_empty());
        for q in [
            "qty:",
            "qty:>=",
            "qty:-1",
            "qty:1.5",
            "qty:=>2",
            "qty:9223372036854775808",
            "ench:",
            "component:",
            "is:no",
        ] {
            assert!(
                search(q, &sources, SearchSort::Relevance, None, || false).is_err(),
                "{q}"
            );
        }
        assert_eq!(
            search("", &sources, SearchSort::Quantity, None, || false).unwrap()[0].item,
            1
        );
        assert_eq!(
            search("", &sources, SearchSort::Relevance, None, || true),
            Err(IndexError::Cancelled)
        );
        let calls = Cell::new(0);
        assert_eq!(
            search(
                "is:duplicate sword",
                &sources,
                SearchSort::Name,
                None,
                || {
                    calls.set(calls.get() + 1);
                    calls.get() > 6
                }
            ),
            Err(IndexError::Cancelled)
        );
        assert!(
            search(
                "is:duplicate",
                &[source("same"), source("same")].map(|mut s| {
                    s.items.truncate(1);
                    s
                }),
                SearchSort::Relevance,
                None,
                || false
            )
            .unwrap()
            .is_empty()
        );
    }
    #[test]
    fn inventory_world_switch_retains_dimensions_not_live_slots_or_pending_consent() {
        let files = Files::default();
        let mut index = InventoryIndex::default();
        index
            .enter_world(&files, "local:A", "minecraft:overworld")
            .unwrap();
        let epoch = index.epoch();
        assert!(!index.history_enabled());
        assert!(
            index
                .store
                .as_mut()
                .unwrap()
                .upsert(&files, source("no-consent"))
                .is_err()
        );
        index.clear_remembered(&files).unwrap();
        assert!(files.bytes.borrow().is_empty());
        assert!(index.request_history(epoch, true).is_err());
        index.request_history(index.epoch(), true).unwrap();
        index
            .enter_world(&files, "local:A", "minecraft:overworld")
            .unwrap();
        assert!(index.history_enabled());
        index
            .store
            .as_mut()
            .unwrap()
            .upsert(&files, source("chest"))
            .unwrap();
        index.live.push(source("player"));
        index.pending = Some(Interaction {
            scope: "local:A".into(),
            dimension: "minecraft:overworld".into(),
            position: [0; 3],
            at: 0,
        });
        let epoch = index.epoch();
        index
            .enter_world(&files, "local:A", "minecraft:the_nether")
            .unwrap();
        assert_eq!(index.epoch(), epoch);
        assert!(index.pending.is_none() && index.live.is_empty());
        assert_eq!(index.sources().len(), 1);
        assert!(!index.sources()[0].live);
        index.request_history(epoch, false).unwrap();
        index
            .enter_world(&files, "local:A", "minecraft:the_nether")
            .unwrap();
        assert!(!index.history_enabled());
        let bytes = files.bytes.borrow().clone();
        index.request_history(epoch, true).unwrap();
        index
            .enter_world(&files, "server:A", "minecraft:the_nether")
            .unwrap();
        assert!(index.sources().is_empty() && !index.history_enabled());
        assert!(index.request_history(epoch, true).is_err());
        index
            .enter_world(&files, "local:A", "minecraft:overworld")
            .unwrap();
        assert_eq!(*files.bytes.borrow(), bytes);
        assert!(!index.history_enabled());
        assert_eq!(index.sources()[0].key, "chest");
        index.clear_remembered(&files).unwrap();
        let saved = InventoryIndexStore::load(&files, "local:A").unwrap();
        assert!(saved.sources.is_empty() && !saved.enabled);
    }

    #[test]
    fn inventory_failed_disable_pauses_writes_and_clear_never_reenables() {
        let files = Files::default();
        let mut index = InventoryIndex::default();
        let world = "local:recording";
        index.enter_world(&files, world, "overworld").unwrap();
        index.request_history(index.epoch(), true).unwrap();
        index.enter_world(&files, world, "overworld").unwrap();
        assert!(index.history_enabled());
        let before = files.bytes.borrow().clone();
        files.fail.set(true);
        index.request_history(index.epoch(), false).unwrap();
        index.enter_world(&files, world, "overworld").unwrap();
        assert!(!index.history_enabled() && index.failed);
        assert!(index.status().unwrap().contains("not saved"));
        assert_eq!(*files.bytes.borrow(), before);
        files.fail.set(false);
        index.clear_remembered(&files).unwrap();
        assert!(!index.history_enabled());
        assert!(!InventoryIndexStore::load(&files, world).unwrap().enabled);
    }

    #[test]
    fn inventory_stale_container_ids_and_reused_window_generation() {
        use mod_api::__private::game::{menu_ref, player_ref};
        let player = player_ref(mod_api::EntityRef::new(mod_api::WorldEpoch::new(7), 12), 99);
        let menu = menu_ref(player, 3, 1);
        let mut index = InventoryIndex::default();
        let chest = source("block|minecraft:overworld|1|-64|3|minecraft:chest");
        index.dimension = chest.dimension.clone();
        index.live.push(chest.clone());
        index.open = Some(OpenMenu {
            menu,
            source: chest.clone(),
            raw: None,
        });
        let request = OpenRequest {
            epoch: index.epoch(),
            revision: index.revision(),
            source: chest.key.clone(),
            item: chest.items[0].clone(),
        };
        assert!(index.selected_source(&request).is_ok());
        let mut wrong = request.clone();
        wrong.item.count += 1;
        assert!(index.selected_source(&wrong).is_err());
        wrong = request.clone();
        wrong.item.variant.push('!');
        assert!(index.selected_source(&wrong).is_err());
        wrong = request.clone();
        wrong.source = "old-id".into();
        assert!(index.selected_source(&wrong).is_err());
        index.retain_menu(Some(menu));
        assert_eq!(index.revision(), request.revision);
        index.retain_menu(Some(menu_ref(player, 3, 2)));
        assert!(index.open.is_none());
        assert!(index.selected_source(&request).is_err());
        index.open = Some(OpenMenu {
            menu,
            source: chest,
            raw: None,
        });
        index
            .enter_world(&Files::default(), "local:B", "minecraft:overworld")
            .unwrap();
        assert!(index.selected_source(&request).is_err());
        index.retain_menu(Some(menu));
        assert_eq!(index.retired_menu, Some(menu));
        index.retain_menu(Some(menu_ref(player, 3, 3)));
        assert!(index.retired_menu.is_none());
    }

    #[test]
    fn inventory_legacy_flag_is_not_consent_and_malformed_files_never_publish() {
        let files = Files::default();
        let path = world_path("local:old").unwrap();
        let mut bytes = encode(true, &[source("legacy")]).unwrap();
        bytes[7] = 1;
        files.write(&path, &bytes).unwrap();
        let legacy = InventoryIndexStore::load(&files, "local:old").unwrap();
        assert!(!legacy.enabled && legacy.sources.len() == 1);
        assert_eq!(files.read(&path).unwrap(), bytes);
        for (at, replacement) in [(7, 99), (8, 3), (13, 128), (17, 0xd8)] {
            let mut malformed = bytes.clone();
            malformed[at] = replacement;
            files.write(&path, &malformed).unwrap();
            let mut index = InventoryIndex::default();
            index
                .enter_world(&files, "local:old", "minecraft:overworld")
                .unwrap();
            assert!(index.failed && index.sources().is_empty());
            assert!(index.request_history(index.epoch(), true).is_err());
            assert!(index.clear_remembered(&files).is_err());
            assert_eq!(files.read(&path).unwrap(), malformed);
        }
        assert!(encode(true, &[source("player")]).is_err());
        assert!(
            encode(
                true,
                &[source("block|minecraft:overworld|7|-64|3|minecraft:chest")]
            )
            .is_err()
        );
    }

    #[test]
    fn inventory_variant_quantities_use_last_template_without_cross_credit() {
        let mut named = item(3, 14);
        named.variant = "named".into();
        let mut held = named.clone();
        held.count = 5;
        let required = [item(1, 80), named, item(4, 80)];
        let available = [item(2, 12), held];
        let deficit = missing(&required, &available).unwrap();
        assert_eq!(
            deficit
                .iter()
                .map(|it| (it.slot, it.count))
                .collect::<Vec<_>>(),
            [(4, 99), (4, 49), (3, 9)]
        );
        let mut live = source("player");
        live.items = required.into();
        let hits = search(
            "is:duplicate qty:80",
            &[live],
            SearchSort::Relevance,
            None,
            || false,
        )
        .unwrap();
        assert_eq!(hits.iter().map(|hit| hit.item).collect::<Vec<_>>(), [0, 2]);
        let mut long = source("long");
        long.items.truncate(1);
        long.items[0].name = "a".repeat(4096);
        let calls = Cell::new(0);
        assert_eq!(
            search("bbb", &[long], SearchSort::Relevance, None, || {
                calls.set(calls.get() + 1);
                calls.get() > 500
            }),
            Err(IndexError::Cancelled)
        );
    }

    #[test]
    fn inventory_store_atomic_roundtrip_world_isolation_validation() {
        let files = Files::default();
        let mut store = InventoryIndexStore::load(&files, "local:世界").unwrap();
        store.set_enabled(&files, true).unwrap();
        store.upsert(&files, source("one")).unwrap();
        assert!(!store.sources()[0].live);
        assert_eq!(
            InventoryIndexStore::load(&files, "local:世界")
                .unwrap()
                .sources(),
            store.sources()
        );
        assert!(
            InventoryIndexStore::load(&files, "server:世界")
                .unwrap()
                .sources()
                .is_empty()
        );
        let baseline = files.bytes.borrow().clone();
        let old = store.sources.clone();
        files.fail.set(true);
        assert!(store.clear(&files).is_err());
        assert_eq!(store.sources, old);
        assert_eq!(*files.bytes.borrow(), baseline);
        files.fail.set(false);
        let mut bad = source("bad");
        bad.items[1].slot = 0;
        assert!(store.upsert(&files, bad).is_err());
        assert_eq!(*files.bytes.borrow(), baseline);
        let mut bad_values = vec![source("")];
        for change in [0, 1, 2, 3, 4] {
            let mut bad = source("bad");
            match change {
                0 => bad.items[0].count = 100,
                1 => bad.items[0].damage = 101,
                2 => bad.observed_at = -1,
                3 => bad.items[0].components = vec!["x".into(); 257],
                _ => bad.items = (0..257).map(|slot| item(slot, 1)).collect(),
            }
            bad_values.push(bad);
        }
        for bad in bad_values {
            assert!(store.upsert(&files, bad).is_err());
        }
        assert_eq!(*files.bytes.borrow(), baseline);
        store.clear(&files).unwrap();
        assert!(
            InventoryIndexStore::load(&files, "local:世界")
                .unwrap()
                .sources()
                .is_empty()
        );
        for scope in ["../x", "a/b", "a\\b", "CON", "a:b", "A", "a"] {
            assert!(world_path(scope).unwrap().owned_by("spotlight"));
        }
        assert_ne!(world_path("A").unwrap(), world_path("a").unwrap());
        assert!(world_path("").is_err());
        assert!(world_path("bad\0scope").is_err());
    }
    #[test]
    fn inventory_codec_rejects_corruption_without_overwriting() {
        assert_eq!(
            encode(false, &[]).unwrap(),
            [0x53, 0x50, 0x49, 0x56, 0, 0, 0, 2, 0, 0, 0, 0, 0]
        );
        let good = encode(true, &[source("one")]).unwrap();
        for cut in 0..good.len() {
            assert!(decode(&good[..cut]).is_err());
        }
        let mut trailing = good.clone();
        trailing.push(0);
        assert!(decode(&trailing).is_err());
        let mut invalid_flag = good.clone();
        invalid_flag[8] = 2;
        assert!(decode(&invalid_flag).is_err());
        let mut huge_count = good.clone();
        huge_count[9..13].copy_from_slice(&i32::MAX.to_be_bytes());
        assert!(decode(&huge_count).is_err());
        let files = Files::default();
        files.bytes.borrow_mut().insert(
            world_path("local:bad").unwrap().as_str().into(),
            trailing.clone(),
        );
        assert!(InventoryIndexStore::load(&files, "local:bad").is_err());
        assert_eq!(files.bytes.borrow().values().next(), Some(&trailing));
        let mut huge = source("huge");
        huge.items[0].variant = "x".repeat(MAX_TEXT + 1);
        assert!(encode(true, &[huge]).is_err());
        assert!(encode(true, &[source("same"), source("same")]).is_err());
        let mut budget = source("budget");
        budget.items = (0..100)
            .map(|n| {
                let mut it = item(n, 1);
                it.variant = "x".repeat(MAX_TEXT);
                it
            })
            .collect();
        assert!(encode(true, &[budget]).is_err());
    }
    #[test]
    fn inventory_deficits_variants_unknown_and_capacity() {
        let required = vec![item(0, 99), item(1, 99)];
        let available = vec![item(2, 99)];
        assert_eq!(
            missing(&required, &available)
                .unwrap()
                .iter()
                .map(|it| it.count)
                .collect::<Vec<_>>(),
            [99]
        );
        let mut variant = item(0, 99);
        variant.variant = "different".into();
        assert_eq!(missing(&required, &[variant]).unwrap().len(), 2);
        let mut unknown = item(0, 1);
        unknown.variant = "unavailable:0".into();
        assert!(!slot_matches(&unknown, &unknown));
        assert_eq!(missing(&[unknown.clone()], &[unknown]).unwrap().len(), 1);
        assert!(missing(&[item(0, u32::MAX)], &[]).is_err());
        assert_eq!(
            missing(&[item(0, 60), item(1, 60)], &[])
                .unwrap()
                .iter()
                .map(|it| it.count)
                .collect::<Vec<_>>(),
            [99, 21]
        );
    }
    #[test]
    fn inventory_metadata_text_is_searchable_bounded_and_iterative() {
        let tag = Tag::compound([
            ("text", Tag::String("寶劍".into())),
            ("nested", Tag::List(vec![Tag::String("鑽石".into())])),
        ]);
        let text = metadata_text(&tag).unwrap();
        assert!(text.contains("寶劍"));
        assert!(text.contains("鑽石"));
        assert!(metadata_text(&Tag::String("x".repeat(MAX_TEXT + 1).as_str().into())).is_err());
        let mut nested = Tag::Int(1);
        for _ in 0..128 {
            nested = Tag::List(vec![nested]);
        }
        assert!(metadata_text(&nested).unwrap().contains("Int(1)"));
    }
    #[test]
    fn inventory_distance_recent_and_name_sorts_are_stable() {
        let mut near = source("near");
        near.position = Some([0, 0, 0]);
        near.observed_at = 10;
        let mut far = source("far");
        far.position = Some([10, 0, 0]);
        far.observed_at = 20;
        let mut other = source("other");
        other.dimension = "minecraft:the_nether".into();
        other.position = Some([0, 0, 0]);
        let sources = [far, other, near];
        let sorted = search(
            "",
            &sources,
            SearchSort::Distance,
            Some(("minecraft:overworld", [0.5, 0.5, 0.5])),
            || false,
        )
        .unwrap();
        assert_eq!(
            sorted.iter().map(|h| h.source).collect::<Vec<_>>(),
            [2, 2, 0, 0, 1, 1]
        );
        assert_eq!(
            search("", &sources, SearchSort::Recent, None, || false).unwrap()[0].source,
            1
        );
        assert_eq!(
            search("", &sources, SearchSort::Name, None, || false).unwrap()[0].source,
            0
        );
    }
    #[test]
    fn inventory_location_replacement_clear_suppression_and_shared_lifetime() {
        let files = Files::default();
        let mut store = InventoryIndexStore::load(&files, "local:test").unwrap();
        store.set_enabled(&files, true).unwrap();
        let mut a = source("block|minecraft:overworld|1|-64|3|minecraft:chest");
        assert_eq!(a.block_id(), Some("minecraft:chest"));
        store.upsert(&files, a.clone()).unwrap();
        a.key = "block|minecraft:overworld|1|-64|3|minecraft:barrel".into();
        store.upsert(&files, a.clone()).unwrap();
        assert_eq!(store.sources.len(), 1);
        a.dimension = "minecraft:the_nether".into();
        assert!(a.block_id().is_none());
        let shared = InventoryIndex::shared();
        shared.borrow_mut().store = Some(store);
        {
            let screen_copy = shared.clone();
            assert_eq!(screen_copy.borrow().sources().len(), 1);
        }
        assert_eq!(shared.borrow().sources().len(), 1);
        shared.borrow_mut().clear_remembered(&files).unwrap();
        assert!(shared.borrow().sources().is_empty());
        assert!(container_compatible("minecraft:hopper", "minecraft:hopper"));
        assert!(!container_compatible(
            "minecraft:stone",
            "minecraft:generic_9x3"
        ));
        assert!(!container_compatible(
            "minecraft:hopper",
            "minecraft:generic_9x3"
        ));
    }
}
