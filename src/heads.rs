//! Remote head browser (minecraft-heads.com) — port of platform/RemoteHeads.kt.
//! HTTP runs OFF-THREAD (std::thread + ureq); results land in an mpsc queue the
//! coordinator drains in `client_tick_post` via `tick()`. Host handles are never
//! moved to the worker (R1 §e). Caps / allowlists / sanitization preserved.
//!
//! Deviations (documented per plan):
//! - Cache lives under `config_files()` (`spotlight/minecraft-heads-<cat>.json`);
//!   `ConfigFiles::write` is an atomic replace and `ConfigPath` rejects symlink /
//!   traversal paths, so Kotlin's temp+ATOMIC_MOVE / NOFOLLOW dance is host-side.
//! - `config_files()` is WorldOnly → cache load/accept only in a world (heads give
//!   needs a world anyway).
//!   in the lock); swap for a registry crate if one is ever pinned.

use std::collections::{BTreeMap, HashMap, HashSet};
use std::io::Read;
use std::sync::{mpsc, Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use mod_api::{ConfigFiles, ConfigPath};
use serde_json::Value;

pub const CATEGORIES: [&str; 10] = [
    "alphabet", "animals", "blocks", "decoration", "food-drinks", "humans", "humanoid",
    "miscellaneous", "monsters", "plants",
];
pub const ENDPOINT: &str = "https://minecraft-heads.com/scripts/api.php";
pub const UA: &str = concat!("Spotlight/", env!("CARGO_PKG_VERSION"), " (Minecraft head browser)");
pub const MAX_BYTES: usize = 16 * 1024 * 1024;
pub const MAX_HEADS: usize = 50_000;
pub const MAX_TOTAL_HEADS: usize = 150_000;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RemoteHead {
    pub id: String,
    pub name: String,
    pub texture: String,
    pub tags: Vec<String>,
}

/// A client-visible head. `stack` is count-one SNBT, or empty when no safe copy exists.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServerHead {
    pub id: String,
    pub name: String,
    pub source: String,
    pub tags: Vec<String>,
    pub stack: String,
}

/// Collect on the client thread. Reads only; never resolves profiles or mutates inventory.
/// Missing client data is omitted. Tab profiles contain no texture properties in this SDK.
pub fn server_heads(host: &dyn mod_api::ClientHost) -> Result<Vec<ServerHead>, String> {
    let player = host.local_player().ok_or("Join a world first")?;
    let level = host.client_session().client_level().ok_or("Join a world first")?;
    let mut result = Vec::new();
    let mut profiles = HashSet::new();
    if let Some(tab) = host.client_session().client_tab_list() {
        for entry in tab.entries {
            if !profiles.insert(entry.uuid) { continue; }
            let id = format!("{:032x}", entry.uuid);
            let stack = profile_stack_snbt(entry.uuid, &entry.name)
                .filter(|s| host.item_from_snbt(s).is_some())
                .unwrap_or_default();
            result.push(ServerHead { id: format!("online:{id}"), name: entry.name, source: "Online".into(), tags: vec!["player".into(), "texture unavailable".into()], stack });

        }
    }
    let mut stacks: Vec<mod_api::ItemStack> = host.local_inventory().unwrap_or_default().into_iter().flatten().collect();
    if let Some(menu) = host.screen_menu() {
        for i in 0..menu.slot_count(host).unwrap_or(0) {
            if let Some(Some(stack)) = menu.slot(host, i) { stacks.push(stack); }
        }
        if let Some(Some(stack)) = menu.carried(host) { stacks.push(stack); }
    }
    let mut entities = level.entities_in(host, [-30_000_000.0, -20_000_000.0, -30_000_000.0], [30_000_000.0, 20_000_000.0, 30_000_000.0]).unwrap_or_default();
    // Local player is not necessarily in a spatial query.
    entities.push(player.entity());
    for entity in entities {
        if let Some(living) = host.living(entity) {
            for slot in mod_api::EquipmentSlot::ALL {
                if let Some(stack) = living.equipment(host, slot) { stacks.push(stack); }
            }
        }
    }
    let mut seen = HashSet::new();
    for mut stack in stacks {
        let item = stack.item().id(host);
        if !matches!(item.as_str(), "minecraft:player_head" | "minecraft:skeleton_skull" | "minecraft:wither_skeleton_skull" | "minecraft:zombie_head" | "minecraft:creeper_head" | "minecraft:dragon_head" | "minecraft:piglin_head") { continue; }
        if stack.set_count(1).is_err() { continue; }
        if let Some(raw) = host.item_to_snbt(&stack) {
            if seen.insert(raw.clone()) {
                let name = host.hover_name(&stack);
                result.push(ServerHead { id: format!("visible:{}", seen.len() - 1), name: if name.is_empty() { item.clone() } else { name }, source: "Visible inventory / equipment".into(), tags: vec!["loaded".into(), "head".into(), item], stack: raw });
            }
        }
    }
    Ok(result)
}

fn profile_stack_snbt(uuid: u128, name: &str) -> Option<String> {
    if name.is_empty() || name.len() > 16 || !name.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_') {
        return None;
    }
    let [a, b, c, d] = [96, 64, 32, 0].map(|shift| (uuid >> shift) as u32 as i32);
    Some(format!(r#"{{id:"minecraft:player_head",count:1,components:{{"minecraft:profile":{{id:[I;{a},{b},{c},{d}],name:"{name}"}}}}}}"#))
}

// --- base64 (standard alphabet) -------------------------------------------
const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

fn b64_encode(data: &[u8]) -> String {
    let mut out = String::new();
    for chunk in data.chunks(3) {
        let b = [chunk[0], chunk.get(1).copied().unwrap_or(0), chunk.get(2).copied().unwrap_or(0)];
        let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
        out.push(B64[((n >> 18) & 63) as usize] as char);
        out.push(B64[((n >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 { B64[((n >> 6) & 63) as usize] as char } else { '=' });
        out.push(if chunk.len() > 2 { B64[(n & 63) as usize] as char } else { '=' });
    }
    out
}

fn b64_decode(s: &str) -> Result<Vec<u8>, String> {
    let s = s.trim_end_matches('=');
    let mut out = Vec::new();
    let mut buf = 0u32;
    let mut bits = 0u32;
    for c in s.chars() {
        let v = match c {
            'A'..='Z' => c as u32 - 'A' as u32,
            'a'..='z' => c as u32 - 'a' as u32 + 26,
            '0'..='9' => c as u32 - '0' as u32 + 52,
            '+' => 62,
            '/' => 63,
            _ => return Err("Invalid base64".into()),
        };
        buf = (buf << 6) | v;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((buf >> bits) as u8);
        }
    }
    Ok(out)
}

fn is_uuid(s: &str) -> bool {
    let b = s.as_bytes();
    if b.len() != 36 {
        return false;
    }
    for (i, &c) in b.iter().enumerate() {
        if matches!(i, 8 | 13 | 18 | 23) {
            if c != b'-' {
                return false;
            }
        } else if !(c as char).is_ascii_hexdigit() {
            return false;
        }
    }
    true
}

/// Allowlisted texture URL → lowercase hash (RemoteHeads.kt:36,73).
fn texture_hash(url: &str) -> Option<String> {
    for prefix in ["https://textures.minecraft.net/texture/", "http://textures.minecraft.net/texture/"] {
        if let Some(h) = url.strip_prefix(prefix) {
            if (32..=64).contains(&h.len()) && h.chars().all(|c| c.is_ascii_hexdigit()) {
                return Some(h.to_lowercase());
            }
        }
    }
    None
}

fn uuid_ints(uuid: &str) -> Option<[i32; 4]> {
    let hex: String = uuid.chars().filter(|c| *c != '-').collect();
    if hex.len() != 32 {
        return None;
    }
    let mut out = [0i32; 4];
    for (i, slot) in out.iter_mut().enumerate() {
        let v = u32::from_str_radix(&hex[i * 8..i * 8 + 8], 16).ok()?;
        *slot = v as i32;
    }
    Some(out)
}

/// RemoteHeads.kt:49-77 (pure). Validates + sanitizes + dedupes by texture URL.
pub fn parse(json: &str) -> Result<Vec<RemoteHead>, String> {
    if json.len() > MAX_BYTES || (json.len() > MAX_BYTES / 3 && json.as_bytes().len() > MAX_BYTES) {
        return Err("Category exceeds 16 MiB".into());
    }
    let root: Value = serde_json::from_str(json).map_err(|e| e.to_string())?;
    let arr = root.as_array().ok_or("Expected JSON array")?;
    if arr.is_empty() || arr.len() > MAX_HEADS {
        return Err("Category must contain 1..50000 heads".into());
    }
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for el in arr {
        let obj = el.as_object().ok_or("Expected object")?;
        let s = |k: &str| -> Result<String, String> {
            obj.get(k).and_then(|v| v.as_str()).map(|x| x.to_string()).ok_or_else(|| format!("Expected string: {k}"))
        };
        let uuid = s("uuid")?;
        if !is_uuid(&uuid) {
            return Err("Invalid head UUID".into());
        }
        let name = s("name")?.replace('§', "&");
        if name.trim().is_empty() || name.chars().count() > 128 || name.chars().any(|c| c.is_control() || c == '§') {
            return Err("Invalid head name".into());
        }
        let tags = s("tags")?;
        if tags.chars().count() > 4096 || tags.chars().any(|c| c.is_control() || c == '§') {
            return Err("Invalid head tags".into());
        }
        let value = s("value")?;
        if !(1..=8192).contains(&value.chars().count()) {
            return Err("Invalid texture size".into());
        }
        let decoded = b64_decode(&value)?;
        let decoded = String::from_utf8(decoded).map_err(|_| "Invalid texture encoding".to_string())?;
        let dv: Value = serde_json::from_str(&decoded).map_err(|e| e.to_string())?;
        let url = dv["textures"]["SKIN"]["url"].as_str().ok_or("Invalid texture URL")?;
        let Some(hash) = texture_hash(url) else { return Err("Invalid texture URL".into()) };
        let safe_url = format!("https://textures.minecraft.net/texture/{hash}");
        if seen.insert(safe_url.clone()) {
            let safe = format!("{{\"textures\":{{\"SKIN\":{{\"url\":\"{safe_url}\"}}}}}}");
            let texture = b64_encode(safe.as_bytes());
            let taglist: Vec<String> = tags.split(',').map(|t| t.trim().to_string()).filter(|t| !t.is_empty()).collect();
            out.push(RemoteHead { id: uuid.to_lowercase(), name, texture, tags: taglist });
        }
    }
    Ok(out)
}

fn cache_path(category: &str) -> Result<ConfigPath, String> {
    ConfigPath::new(&format!("spotlight/minecraft-heads-{category}.json")).map_err(|e| e.to_string())
}

/// SNBT stack for `ClientHost::item_from_snbt` and `ClientHost::give_stack`.
pub fn stack_snbt(head: &RemoteHead) -> Option<String> {
    if !is_uuid(&head.id) { return None; }
    let [a, b, c, d] = uuid_ints(&head.id)?;
    let texture = serde_json::to_string(&head.texture).ok()?;
    let name = serde_json::to_string(&head.name).ok()?;
    Some(format!("{{id:\"minecraft:player_head\",count:1,components:{{\"minecraft:profile\":{{id:[I;{a},{b},{c},{d}],name:\"MinecraftHeads\",properties:[{{name:\"textures\",value:{texture}}}]}},\"minecraft:custom_name\":{name}}}}}"))
}

/// `/give @s minecraft:player_head[...]` with a resolved profile + custom name
/// (Kotlin HeadDatabase.kt:140-144 ResolvableProfile). Server-authoritative.
pub fn give_command(head: &RemoteHead) -> String {
    let [a, b, c, d] = uuid_ints(&head.id).unwrap_or([0; 4]);
    let name_json = serde_json::to_string(&head.name).unwrap_or_else(|_| "\"\"".into());
    format!(
        "/give @s minecraft:player_head[minecraft:profile={{id:[I;{a},{b},{c},{d}],name:\"MinecraftHeads\",properties:[{{name:\"textures\",value:\"{}\"}}]}},minecraft:custom_name='{name_json}']",
        head.texture
    )
}

// --- off-thread fetch ------------------------------------------------------
fn download(category: &str) -> Result<String, String> {
    if !CATEGORIES.contains(&category) {
        return Err("Unknown category".into());
    }
    let agent = ureq::AgentBuilder::new()
        .redirects(0) // Redirect.NEVER
        .timeout_connect(Duration::from_secs(5))
        .timeout(Duration::from_secs(60))
        .build();
    let url = format!("{ENDPOINT}?cat={category}&tags=true");
    let resp = agent
        .get(&url)
        .set("Accept", "application/json")
        .set("User-Agent", UA)
        .call()
        .map_err(|e| match e {
            ureq::Error::Status(code, _) => format!("Minecraft Heads HTTP {code}"),
            ureq::Error::Transport(t) => t.to_string(),
        })?;
    if resp.status() != 200 {
        return Err(format!("Minecraft Heads HTTP {}", resp.status()));
    }
    let mut buf = String::new();
    resp.into_reader().take((MAX_BYTES + 1) as u64).read_to_string(&mut buf).map_err(|e| e.to_string())?;
    if buf.len() > MAX_BYTES {
        return Err("Category exceeds 16 MiB".into());
    }
    Ok(buf)
}

enum Msg {
    Fetched { category: String, result: Result<String, String> },
    Done,
}

pub struct RemoteHeads {
    categories: BTreeMap<String, Vec<RemoteHead>>,
    status: String,
    pending: bool,
    had_error: bool,
    refreshed_at: HashMap<String, Instant>,
    last_request: Arc<Mutex<Option<Instant>>>,
    tx: mpsc::Sender<Msg>,
    rx: mpsc::Receiver<Msg>,
}

impl Default for RemoteHeads {
    fn default() -> Self {
        Self::new()
    }
}

impl RemoteHeads {
    pub fn new() -> Self {
        let (tx, rx) = mpsc::channel();
        RemoteHeads {
            categories: BTreeMap::new(),
            status: "Legacy API deprecated · Load online explicitly".into(),
            pending: false,
            had_error: false,
            refreshed_at: HashMap::new(),
            last_request: Arc::new(Mutex::new(None)),
            tx,
            rx,
        }
    }

    pub fn status(&self) -> &str {
        &self.status
    }
    pub fn pending(&self) -> bool {
        self.pending
    }

    pub fn heads(&self, category: Option<&str>) -> Vec<RemoteHead> {
        match category {
            Some(c) => self.categories.get(c).cloned().unwrap_or_default(),
            None => {
                let mut seen = HashSet::new();
                self.categories.values().flatten().filter(|h| seen.insert(h.texture.clone())).cloned().collect()
            }
        }
    }

    /// init: load each cached category, per-category failure isolated.
    pub fn load_caches(&mut self, files: &dyn ConfigFiles) {
        for cat in CATEGORIES {
            let path = match cache_path(cat) {
                Ok(p) => p,
                Err(e) => {
                    self.status = format!("Cache {cat}: {e} · Other cached heads retained");
                    continue;
                }
            };
            let bytes = match files.read(&path) {
                Ok(b) => b,
                Err(mod_api::ConfigFileError::NotFound) => continue,
                Err(e) => {
                    self.status = format!("Cache {cat}: {e} · Other cached heads retained");
                    continue;
                }
            };
            let result = (|| -> Result<(), String> {
                if bytes.len() > MAX_BYTES {
                    return Err("Category cache exceeds 16 MiB".into());
                }
                let json = String::from_utf8(bytes).map_err(|_| "Invalid category cache".to_string())?;
                let parsed = parse(&json)?;
                let total: usize = self.categories.values().map(|v| v.len()).sum();
                if total + parsed.len() > MAX_TOTAL_HEADS {
                    return Err("Cache exceeds 150000 heads".into());
                }
                self.categories.insert(cat.to_string(), parsed);
                Ok(())
            })();
            match result {
                Ok(()) => self.status = "Cached categories available · Legacy API deprecated · Refresh explicitly".into(),
                Err(e) => self.status = format!("Cache {cat}: {e} · Other cached heads retained"),
            }
        }
    }

    fn accept(&mut self, category: &str, json: &str, files: &dyn ConfigFiles) -> Result<(), String> {
        let parsed = parse(json)?;
        let others: usize = self.categories.iter().filter(|(k, _)| k.as_str() != category).map(|(_, v)| v.len()).sum();
        if others + parsed.len() > MAX_TOTAL_HEADS {
            return Err("Cache exceeds 150000 heads".into());
        }
        files.write(&cache_path(category)?, json.as_bytes()).map_err(|e| e.to_string())?;
        self.categories.insert(category.to_string(), parsed);
        Ok(())
    }

    /// RemoteHeads.kt:127-158: single pending guard, ≥60s per-category refresh,
    /// sequential chain with ≥1s spacing. Worker does pure HTTP only.
    pub fn refresh(&mut self, category: Option<&str>, force: bool) -> Result<(), String> {
        if let Some(c) = category {
            if !CATEGORIES.contains(&c) {
                return Err("Unknown category".into());
            }
        }
        if self.pending {
            return Err("Online load already running".into());
        }
        let now = Instant::now();
        let requested: Vec<String> = match category {
            Some(c) => vec![c.to_string()],
            None => CATEGORIES.iter().map(|s| s.to_string()).collect(),
        }
        .into_iter()
        .filter(|c| {
            !self.categories.contains_key(c)
                || (force && self.refreshed_at.get(c).map(|t| now.duration_since(*t) >= Duration::from_secs(60)).unwrap_or(true))
        })
        .collect();
        if requested.is_empty() {
            self.status = "Minecraft Heads loaded · Legacy API deprecated · Refresh explicitly".into();
            return Ok(());
        }
        self.pending = true;
        self.had_error = false;
        self.status = format!("Loading {} · Cached heads remain available", category.unwrap_or("all categories sequentially"));
        let tx = self.tx.clone();
        let last = self.last_request.clone();
        thread::spawn(move || {
            for cat in requested {
                // ≥1s spacing between requests (lastRequest scheduler).
                let wait = {
                    let mut lr = last.lock().unwrap();
                    let w = lr.map(|prev| Duration::from_secs(1).saturating_sub(prev.elapsed())).unwrap_or(Duration::ZERO);
                    *lr = Some(Instant::now());
                    w
                };
                if !wait.is_zero() {
                    thread::sleep(wait);
                }
                let result = download(&cat);
                let _ = tx.send(Msg::Fetched { category: cat, result });
            }
            let _ = tx.send(Msg::Done);
        });
        Ok(())
    }

    /// Drain worker results on a hook thread (coordinator: client_tick_post).
    pub fn tick(&mut self, files: &dyn ConfigFiles) {
        while let Ok(msg) = self.rx.try_recv() {
            match msg {
                Msg::Fetched { category, result } => match result {
                    Ok(json) => match self.accept(&category, &json, files) {
                        Ok(()) => {
                            self.refreshed_at.insert(category, Instant::now());
                        }
                        Err(e) => {
                            self.had_error = true;
                            self.status = format!("Online load failed: {e} · Prior category caches retained");
                        }
                    },
                    Err(e) => {
                        self.had_error = true;
                        self.status = format!("Online load failed: {e} · Prior category caches retained");
                    }
                },
                Msg::Done => {
                    self.pending = false;
                    self.status = if self.had_error {
                        "Online load failed · Prior category caches retained".into()
                    } else {
                        "Minecraft Heads loaded · Legacy API deprecated · Refresh explicitly".into()
                    };
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn head_json(uuid: &str, name: &str, tags: &str, url: &str) -> String {
        let inner = format!("{{\"textures\":{{\"SKIN\":{{\"url\":\"{url}\"}}}}}}");
        let value = b64_encode(inner.as_bytes());
        format!("[{{\"uuid\":\"{uuid}\",\"name\":\"{name}\",\"tags\":\"{tags}\",\"value\":\"{value}\"}}]")
    }

    const UUID: &str = "123e4567-e89b-12d3-a456-426614174000";
    const HASH: &str = "abcdef0123456789abcdef0123456789";

    #[test]
    fn scope20_user_agent_uses_package_version() {
        assert_eq!(UA, format!("Spotlight/{} (Minecraft head browser)", env!("CARGO_PKG_VERSION")));
    }

    #[test]
    fn creative_stack_escapes_names_and_rejects_invalid_uuid() {
        let h = RemoteHead { id: UUID.into(), name: "O'Brien \"head\"".into(), texture: "abc".into(), tags: vec![] };
        let snbt = stack_snbt(&h).unwrap();
        assert!(snbt.contains("O'Brien \\\"head\\\""));
        assert!(snbt.contains("minecraft:profile"));
        assert!(stack_snbt(&RemoteHead { id: "bad".into(), ..h }).is_none());
    }

    #[test]
    fn tab_profile_stack_is_bounded_and_preserves_uuid() {
        let uuid = 0x123e4567_e89b12d3_a4564266_14174000;
        assert_eq!(profile_stack_snbt(uuid, "Notch").unwrap(),
            "{id:\"minecraft:player_head\",count:1,components:{\"minecraft:profile\":{id:[I;306070887,-392490285,-1537850778,337068032],name:\"Notch\"}}}");
        for name in ["", "12345678901234567", "bad\"name", "bad\nname", "é"] {
            assert!(profile_stack_snbt(uuid, name).is_none());
        }
        assert!(profile_stack_snbt(0, "Player_123456789").is_some());
    }

    #[test]
    fn base64_roundtrip() {
        for s in ["", "a", "ab", "abc", "abcd", "{\"textures\":{}}"] {
            assert_eq!(b64_decode(&b64_encode(s.as_bytes())).unwrap(), s.as_bytes());
        }
        assert_eq!(b64_encode(b"abc"), "YWJj");
        assert_eq!(b64_encode(b"ab"), "YWI=");
    }

    #[test]
    fn parse_valid_sanitizes_and_dedupes() {
        let url = format!("http://textures.minecraft.net/texture/{}", HASH.to_uppercase());
        let json = head_json(UUID, "Cool §Head", "a, b ,,c", &url);
        // duplicate entry with same texture (different uuid) must dedupe
        let dup = head_json("223e4567-e89b-12d3-a456-426614174000", "Other", "x", &url);
        let combined = format!("[{},{}]", &json[1..json.len() - 1], &dup[1..dup.len() - 1]);
        let heads = parse(&combined).unwrap();
        assert_eq!(heads.len(), 1);
        let h = &heads[0];
        assert_eq!(h.id, UUID);
        assert_eq!(h.name, "Cool &Head");
        assert_eq!(h.tags, vec!["a", "b", "c"]);
        // sanitized texture decodes to lowercase https url
        let dec = String::from_utf8(b64_decode(&h.texture).unwrap()).unwrap();
        assert!(dec.contains(&format!("https://textures.minecraft.net/texture/{HASH}")));
    }

    #[test]
    fn parse_rejects_bad_inputs() {
        assert!(parse("not json").is_err());
        assert!(parse("{}").is_err()); // not array
        assert!(parse("[]").is_err()); // empty
        let bad_uuid = head_json("nope", "n", "", &format!("https://textures.minecraft.net/texture/{HASH}"));
        assert!(parse(&bad_uuid).is_err());
        let bad_url = head_json(UUID, "n", "", "https://evil.example/texture/abc");
        assert!(parse(&bad_url).is_err());
        let short_hash = head_json(UUID, "n", "", "https://textures.minecraft.net/texture/abc");
        assert!(parse(&short_hash).is_err());
        let ctrl = head_json(UUID, "bad\u{0007}name", "", &format!("https://textures.minecraft.net/texture/{HASH}"));
        assert!(parse(&ctrl).is_err());
        let no_value = format!("[{{\"uuid\":\"{UUID}\",\"name\":\"n\",\"tags\":\"\"}}]");
        assert!(parse(&no_value).is_err());
    }

    #[test]
    fn uuid_and_give_command() {
        assert!(is_uuid(UUID));
        assert!(!is_uuid("123e4567e89b12d3a456426614174000"));
        let h = RemoteHead { id: UUID.into(), name: "A\"B".into(), texture: b64_encode(b"{}"), tags: vec![] };
        let cmd = give_command(&h);
        assert!(cmd.starts_with("/give @s minecraft:player_head[minecraft:profile={id:[I;"));
        assert!(cmd.contains("name:\"MinecraftHeads\""));
        assert!(cmd.contains("minecraft:custom_name='\"A\\\"B\"'"));
    }

    #[test]
    fn refresh_guard_and_category_validation() {
        let mut r = RemoteHeads::new();
        assert!(r.refresh(Some("bogus"), true).is_err());
        // no network in tests: pending guard exercised via direct flag
        r.pending = true;
        assert_eq!(r.refresh(None, true).unwrap_err(), "Online load already running");
    }
}
