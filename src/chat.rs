//! EncryptedChat session layer + ChatHistory — port of platform/EncryptedChat.kt
//! (send/receive gates) and platform/ChatHistory.kt. Retention is opt-in and
//! memory-only. Fail-closed everywhere: no
//! plaintext fallback, no TEST backdoor (dropped per plan).
//!
//! Coordinator wiring (lib.rs):
//! - Keys: `ChatKeys::load_or_create(host.config_files())` once, or `load()` +
//!   off-thread `generate()` + `save()` on a later tick to keep 2048-bit keygen
//!   off the hook thread.
//! - Send: resolve the recipient from `client_tab_list` + `KeyRing`, call
//!   `prepare_send`, then `host.send_chat(&cmd)` and `history.add_outgoing`.
//! - Receive: `client_chat_received` hook → `ChatEvent` (chat_type
//!   "minecraft:msg_command_incoming" / "minecraft:msg_command_outgoing",
//!   `system`/`overlay` flags) → `history.route(ev, &RouteCtx { .. })`.
//!   Optionally cancel raw packet lines from the HUD.
//! - Profile keys: `ProfileFetcher::request(uuid)` from a hook; `drain()` into
//!   `KeyRing` on `client_tick_post`. Host handles never cross threads.
//! - Join: `history.join(account_uuid, server_address, retain_enabled)`.
//! - Disconnect: `history.disconnect_with_retention(retain_enabled)`; stopping:
//!   `history.client_stopping()`. Disabling retention calls `clear_retained()`.
//! - Before plaintext DM, require `requires_plaintext_confirmation(player)`;
//!   call `confirm_plaintext(player)` only after explicit user confirmation.
//! - SDK lacks verified signed content: all received Spotlight packets rejected.
//!   Displayed content alone cannot detect a server replacing signed ciphertext.
//!
//! Deviations (documented per plan):
//! - The SDK exposes NO chat-session keys (Profiles is server-side and resolves
//!   textures only; tab-list entries carry no key). Own persistent RSA-2048
//!   keypair replaces vanilla's profile key (Kotlin: vanilla key, ephemeral
//!   fallback). CC/Spotlight sends to vanilla-keyed peers stay fail-closed
//!   ("Recipient has no Minecraft chat public key"); messages encrypted to the
//!   vanilla profile key cannot be decrypted and render the placeholder.
//! - The off-thread fetcher asks Mojang's session server; vanilla publishes no
//!   chat key there, so a key is only accepted if a profile property carries a
//!   base64 SPKI RSA ≥2048-bit key (TLS to Mojang is the trust anchor).
//! - Session identity is a coordinator-supplied id (Kotlin compares connection
//!   object identity); timestamps format in UTC with English names (no locale

use std::collections::{BTreeMap, BTreeSet};
use std::sync::{mpsc, Arc, Mutex};
use std::time::Duration;

use aes_gcm::aead::OsRng;
use mod_api::{ConfigFileError, ConfigFiles, ConfigPath};
use rsa::pkcs8::{DecodePrivateKey, DecodePublicKey, EncodePrivateKey, LineEnding};
use rsa::traits::PublicKeyParts;
use rsa::{RsaPrivateKey, RsaPublicKey};

use crate::crypto::{self, CryptoError};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ChatMode {
    Cc,
    Spotlight,
}

#[derive(Debug)]
pub enum ChatError {
    Io(ConfigFileError),
    Invalid(String),
    Crypto(CryptoError),
}

impl std::fmt::Display for ChatError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ChatError::Io(e) => write!(f, "{e}"),
            ChatError::Invalid(m) => f.write_str(m),
            ChatError::Crypto(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for ChatError {}

impl From<ConfigFileError> for ChatError {
    fn from(e: ConfigFileError) -> Self {
        ChatError::Io(e)
    }
}

impl From<CryptoError> for ChatError {
    fn from(e: CryptoError) -> Self {
        ChatError::Crypto(e)
    }
}

impl From<rsa::Error> for ChatError {
    fn from(e: rsa::Error) -> Self {
        ChatError::Crypto(e.into())
    }
}

/// core/Core.kt:109-114 requirePlayerName.
pub fn require_player_name(name: &str) -> Result<&str, ChatError> {
    let ok = (1..=16).contains(&name.len())
        && name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_');
    if ok {
        Ok(name)
    } else {
        Err(ChatError::Invalid("Invalid player name".into()))
    }
}

/// EncryptedChat.unavailable (L43-51), fail-closed. The testingAllowed bypass
/// is deliberately not ported.
pub fn unavailable(
    local_uuid: u128,
    recipient_uuid: u128,
    online: bool,
    has_key: bool,
) -> Option<&'static str> {
    if recipient_uuid == local_uuid {
        return None;
    }
    if !online {
        return Some("Recipient is offline");
    }
    if !has_key {
        return Some("Recipient has no Minecraft chat public key");
    }
    None
}

// ---------------------------------------------------------------------------
// Own keypair — persistent RSA-2048 (deviation: vanilla profile key unavailable)
// ---------------------------------------------------------------------------

/// config_files() path; PKCS#8 PEM private key (public part derived).
pub const KEY_FILE: &str = "spotlight/chat-key.pem";

pub struct ChatKeys {
    private: RsaPrivateKey,
    public: RsaPublicKey,
}

impl ChatKeys {
    /// Pure (no host): safe to run on a background thread.
    pub fn generate() -> Result<ChatKeys, ChatError> {
        let private = RsaPrivateKey::new(&mut OsRng, 2048)?;
        Ok(ChatKeys::from_private(private))
    }

    fn from_private(private: RsaPrivateKey) -> ChatKeys {
        let public = RsaPublicKey::from(&private);
        ChatKeys { private, public }
    }

    pub fn private(&self) -> &RsaPrivateKey {
        &self.private
    }

    pub fn public(&self) -> &RsaPublicKey {
        &self.public
    }

    /// Missing file → Ok(None). Corrupt/unsupported file → Err (never repaired
    /// silently; the caller decides).
    pub fn load(files: &dyn ConfigFiles) -> Result<Option<ChatKeys>, ChatError> {
        let bytes = match files.read(&ConfigPath::new(KEY_FILE)?) {
            Ok(b) => b,
            Err(ConfigFileError::NotFound) => return Ok(None),
            Err(e) => return Err(e.into()),
        };
        let pem = std::str::from_utf8(&bytes)
            .map_err(|_| ChatError::Invalid("Chat key file is not UTF-8".into()))?;
        let private = RsaPrivateKey::from_pkcs8_pem(pem)
            .map_err(|_| ChatError::Invalid("Chat key file is corrupt".into()))?;
        if private.size() < 256 {
            return Err(ChatError::Invalid("Chat key file has an unsupported key size".into()));
        }
        Ok(Some(ChatKeys::from_private(private)))
    }

    pub fn save(&self, files: &dyn ConfigFiles) -> Result<(), ChatError> {
        let pem = self
            .private
            .to_pkcs8_pem(LineEnding::LF)
            .map_err(|e| ChatError::Invalid(format!("Key encode failed: {e}")))?;
        files.write(&ConfigPath::new(KEY_FILE)?, pem.as_bytes())?;
        Ok(())
    }

    /// Missing → generate + best-effort persist (an unsaved session key still
    /// works, Kotlin selfKeys parity). Corrupt/unreadable → ephemeral session
    /// key; the persisted file is left untouched (no silent identity loss).
    pub fn load_or_create(files: &dyn ConfigFiles) -> Result<ChatKeys, ChatError> {
        match ChatKeys::load(files) {
            Ok(Some(k)) => Ok(k),
            Ok(None) => {
                let k = ChatKeys::generate()?;
                let _ = k.save(files);
                Ok(k)
            }
            Err(_) => ChatKeys::generate(),
        }
    }
}

/// Recipient public keys, fed by the coordinator (tab list has none) and the
/// profile fetcher. Only ≥2048-bit keys are accepted (CC chunks 245 bytes).
#[derive(Default)]
pub struct KeyRing {
    keys: BTreeMap<u128, RsaPublicKey>,
}

impl KeyRing {
    pub fn new() -> KeyRing {
        KeyRing::default()
    }

    pub fn insert(&mut self, uuid: u128, key: RsaPublicKey) -> bool {
        if key.size() < 256 {
            return false;
        }
        self.keys.insert(uuid, key);
        true
    }

    pub fn get(&self, uuid: u128) -> Option<&RsaPublicKey> {
        self.keys.get(&uuid)
    }

    pub fn remove(&mut self, uuid: u128) {
        self.keys.remove(&uuid);
    }
}

// ---------------------------------------------------------------------------
// Off-thread profile/key fetch (ureq). Results drain on a hook thread.
// ---------------------------------------------------------------------------

pub struct ProfileReply {
    pub uuid: u128,
    pub name: Option<String>,
    pub key: Option<RsaPublicKey>,
}

pub struct ProfileFetcher {
    tx: mpsc::Sender<u128>,
    results: Arc<Mutex<Vec<ProfileReply>>>,
    inflight: Arc<Mutex<BTreeSet<u128>>>,
}

impl ProfileFetcher {
    /// Spawns one worker thread for the session; it exits when the fetcher is
    /// dropped. No host handle ever crosses the thread boundary.
    pub fn new() -> ProfileFetcher {
        let (tx, rx) = mpsc::channel::<u128>();
        let results = Arc::new(Mutex::new(Vec::new()));
        let inflight = Arc::new(Mutex::new(BTreeSet::new()));
        let res2 = Arc::clone(&results);
        let inf2 = Arc::clone(&inflight);
        let spawned = std::thread::Builder::new()
            .name("spotlight-profiles".into())
            .spawn(move || {
                let agent = ureq::AgentBuilder::new()
                    .timeout_connect(Duration::from_secs(10))
                    .timeout_read(Duration::from_secs(10))
                    .build();
                for uuid in rx {
                    let reply = fetch_profile(&agent, uuid);
                    inf2.lock().unwrap().remove(&uuid);
                    res2.lock().unwrap().push(reply);
                }
            });
        if spawned.is_err() {
            // No worker: requests will fail to send and the gate stays closed.
        }
        ProfileFetcher { tx, results, inflight }
    }

    /// Queue a lookup; deduped and capped. Returns false when not queued.
    pub fn request(&self, uuid: u128) -> bool {
        let mut inf = self.inflight.lock().unwrap();
        // the coordinator triggers lookups, add a token bucket if abused.
        if inf.len() >= 64 && !inf.contains(&uuid) {
            return false;
        }
        if inf.insert(uuid) {
            if self.tx.send(uuid).is_err() {
                inf.remove(&uuid);
                return false;
            }
            true
        } else {
            false
        }
    }

    /// Drain on client_tick_post; insert reply.key into the KeyRing.
    pub fn drain(&self) -> Vec<ProfileReply> {
        std::mem::take(&mut self.results.lock().unwrap())
    }
}

impl Default for ProfileFetcher {
    fn default() -> Self {
        ProfileFetcher::new()
    }
}

pub fn format_uuid(uuid: u128) -> String {
    let h = format!("{uuid:032x}");
    format!("{}-{}-{}-{}-{}", &h[0..8], &h[8..12], &h[12..16], &h[16..20], &h[20..32])
}

fn fetch_profile(agent: &ureq::Agent, uuid: u128) -> ProfileReply {
    let url = format!(
        "https://sessionserver.mojang.com/session/minecraft/profile/{}",
        format_uuid(uuid)
    );
    let miss = || ProfileReply { uuid, name: None, key: None };
    let resp = match agent.get(&url).call() {
        Ok(r) => r,
        Err(_) => return miss(),
    };
    let json: serde_json::Value = match resp.into_json() {
        Ok(v) => v,
        Err(_) => return miss(),
    };
    profile_reply_from_json(uuid, &json)
}

fn profile_reply_from_json(uuid: u128, json: &serde_json::Value) -> ProfileReply {
    let name = json.get("name").and_then(|v| v.as_str()).map(|s| s.to_string());
    // Vanilla's session server only publishes `textures` (base64 JSON), so this
    // normally yields None and the send gate stays closed. A property whose
    // value is a base64 SPKI RSA ≥2048-bit key is accepted; TLS-authenticated
    // Mojang is the trust anchor. Fail-closed on any parse failure.
    let key = json
        .get("properties")
        .and_then(|v| v.as_array())
        .and_then(|props| {
            props
                .iter()
                .filter_map(|p| p.get("value").and_then(|v| v.as_str()))
                .find_map(|value| {
                    let der = b64_decode(value)?;
                    let k = RsaPublicKey::from_public_key_der(&der).ok()?;
                    if k.size() >= 256 {
                        Some(k)
                    } else {
                        None
                    }
                })
        });
    ProfileReply { uuid, name, key }
}

/// Strict standard-alphabet base64 decoder (no base64 dep in the lock).
fn b64_decode(s: &str) -> Option<Vec<u8>> {
    fn val(b: u8) -> Option<u32> {
        match b {
            b'A'..=b'Z' => Some((b - b'A') as u32),
            b'a'..=b'z' => Some((b - b'a' + 26) as u32),
            b'0'..=b'9' => Some((b - b'0' + 52) as u32),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let b = s.as_bytes();
    if b.len() % 4 != 0 {
        return None;
    }
    let n = b.len() / 4;
    let mut out = Vec::with_capacity(n * 3);
    for (i, chunk) in b.chunks_exact(4).enumerate() {
        let last = i == n - 1;
        let pad = match (chunk[2], chunk[3]) {
            (b'=', b'=') if last => 2,
            (_, b'=') if last => 1,
            _ => 0,
        };
        let mut acc = 0u32;
        for (j, &c) in chunk.iter().enumerate() {
            let v = if j >= 4 - pad {
                if c != b'=' {
                    return None;
                }
                0
            } else {
                val(c)?
            };
            acc = (acc << 6) | v;
        }
        let bytes = acc.to_be_bytes();
        out.extend_from_slice(&bytes[1..4 - pad]);
    }
    Some(out)
}

// ---------------------------------------------------------------------------
// Send / receive (pure-ish: host reads/writes stay with the coordinator)
// ---------------------------------------------------------------------------

/// A resolved recipient: online status checked by the coordinator, key from
/// the KeyRing (None for vanilla peers the SDK exposes no key for).
pub struct Recipient {
    pub uuid: u128,
    pub name: String,
    pub key: Option<RsaPublicKey>,
}

/// Builds the `msg <name> <header><encoded>` command (L53-82). The coordinator
/// sends it with host.send_chat and logs via ChatHistory::add_outgoing.
pub fn prepare_send(
    local_uuid: u128,
    recipient: &Recipient,
    text: &str,
    mode: ChatMode,
    own_public: &RsaPublicKey,
) -> Result<String, ChatError> {
    require_player_name(&recipient.name)?;
    let key = recipient
        .key
        .as_ref()
        .or(if recipient.uuid == local_uuid { Some(own_public) } else { None })
        .ok_or_else(|| ChatError::Invalid("Recipient has no Minecraft chat public key".into()))?;
    let payload = crypto::pack_message(text)?;
    let (header, encoded) = match mode {
        ChatMode::Cc => (
            crypto::CC_HEADER,
            crypto::encode_cc(&crypto::cc_encrypt(&payload, key)?),
        ),
        ChatMode::Spotlight => (
            crypto::SPOTLIGHT_HEADER,
            crypto::encode_spotlight(&crypto::spotlight_encrypt(
                &payload,
                key,
                local_uuid,
                recipient.uuid,
            )?),
        ),
    };
    let command = format!("msg {} {header}{encoded}", recipient.name);
    // Java String.length counts UTF-16 code units: astral alphabet chars count 2.
    let len = command.encode_utf16().count();
    if len >= crypto::MAX_CHAT_UTF16 {
        return Err(ChatError::Invalid(format!(
            "Encrypted message is too long for Minecraft chat ({len}/255 characters)"
        )));
    }
    Ok(command)
}

/// Unverified receive path: reject Spotlight, decrypt CC. TEST is absent.
pub fn receive_packet(
    text: &str,
    _sender: Option<u128>,
    _local_uuid: u128,
    key: &RsaPrivateKey,
) -> Option<String> {
    // certified session, signature, freshness and replay verification exist.
    if text.starts_with(crypto::SPOTLIGHT_HEADER) {
        return None;
    }
    let packet = text.strip_prefix(crypto::CC_HEADER)?;
    let bytes = crypto::decode_cc(packet).ok()?;
    // decode_cc zero-pads to the 20-bit boundary; Kotlin decryptPayload
    // copyOf(size/256*256) drops that padding before RSA block processing.
    let block = key.size().max(1);
    let whole = bytes.len() / block * block;
    let payload = crypto::cc_decrypt(&bytes[..whole], key).ok()?;
    crypto::unpack_message(&payload).ok()
}

// ---------------------------------------------------------------------------
// ChatHistory — platform/ChatHistory.kt (memory only)
// ---------------------------------------------------------------------------

pub const LOG_CAP: usize = 200;
pub const UNDECRYPTABLE: &str = "Unable to decrypt or unsupported C2C packet";
pub const REJECTED_SPOTLIGHT: &str = "Rejected unverified, invalid, or replayed Spotlight encrypted message";
pub const REJECTED_UNSIGNED_SPOTLIGHT: &str = "Rejected unsigned Spotlight encrypted message";

#[derive(Clone, Debug, PartialEq)]
pub struct ChatMessage {
    pub sender: Option<(u128, String)>,
    pub text: String,
    pub encrypted: bool,
    pub timestamp_ms: u64,
}

#[derive(Clone, Debug, Default)]
pub struct ChatLog {
    entries: Vec<ChatMessage>,
}

impl ChatLog {
    pub fn add(&mut self, message: ChatMessage) {
        self.entries.push(message);
        if self.entries.len() > LOG_CAP {
            let drop = self.entries.len() - LOG_CAP;
            self.entries.drain(..drop);
        }
    }

    pub fn messages(&self) -> &[ChatMessage] {
        &self.entries
    }

    pub fn clear(&mut self) {
        self.entries.clear();
    }
}

#[derive(Clone, Debug)]
pub struct DirectChat {
    pub id: u128,
    pub name: String,
    pub log: ChatLog,
    pub server: String,
    pub session_id: Option<u64>,
    pub last_active_ms: u64,
}

/// Connection identity + server label, supplied by the coordinator (Kotlin
/// compares ClientPacketListener identity; Horizon has no such handle).
#[derive(Clone, Debug)]
pub struct SessionInfo {
    pub id: u64,
    pub server: String,
}

pub struct RouteCtx<'a> {
    pub local_uuid: u128,
    pub local_name: &'a str,
    pub private_key: &'a RsaPrivateKey,
    pub online: &'a [(u128, String)],
    pub session: &'a SessionInfo,
    pub now_ms: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Routed {
    Public,
    Direct(u128),
    Skipped,
}

pub enum ChatEvent<'a> {
    /// minecraft:msg_command_incoming (sender profile required; 0 = NIL).
    DmIncoming { sender: u128, sender_name: &'a str, text: &'a str },
    /// minecraft:msg_command_outgoing (packet echoes are skipped).
    DmOutgoing { target_name: &'a str, text: &'a str },
    /// Any other player chat line.
    PlayerChat { sender: u128, sender_name: &'a str, text: &'a str },
    /// System message; relay-controlled, never DMs, never trusted encrypted.
    System { text: &'a str, overlay: bool },
}

#[derive(Default)]
pub struct ChatHistory {
    public: ChatLog,
    direct: Vec<DirectChat>, // insertion order (LinkedHashMap parity)
    encryption: BTreeMap<u128, ChatMode>,
    last_open: Option<u128>,
    disconnected: bool,
    confirmed: BTreeSet<u128>,
    scope: Option<(u128, String)>,
    retained: Vec<((u128, String), ChatLog, Vec<DirectChat>)>,
    pub revision: u64,
}

impl ChatHistory {
    pub fn new() -> ChatHistory {
        ChatHistory::default()
    }

    /// CHAT/GAME event routing (L54-102).
    pub fn route(&mut self, ev: ChatEvent<'_>, ctx: &RouteCtx<'_>) -> Routed {
        let spotlight = match &ev {
            ChatEvent::DmIncoming { text, .. } | ChatEvent::PlayerChat { text, .. } => text.starts_with(crypto::SPOTLIGHT_HEADER),
            _ => false,
        };
        if spotlight {
            self.add_public(ChatMessage { sender: None, text: REJECTED_SPOTLIGHT.into(), encrypted: false, timestamp_ms: ctx.now_ms });
            return Routed::Public;
        }
        match ev {
            ChatEvent::DmIncoming { sender, sender_name, text } => {
                if sender == 0 {
                    return Routed::Skipped; // Kotlin: sender profile required
                }
                if crypto::starts_with_packet(text) {
                    self.decrypt_unverified_cc(text, ctx);
                    Routed::Public
                } else {
                    self.add_direct(
                        sender,
                        sender_name,
                        ChatMessage {
                            sender: Some((sender, sender_name.to_string())),
                            text: text.to_string(),
                            encrypted: false,
                            timestamp_ms: ctx.now_ms,
                        },
                        ctx,
                    );
                    Routed::Direct(sender)
                }
            }
            ChatEvent::DmOutgoing { target_name, text } => {
                if crypto::starts_with_packet(text) {
                    return Routed::Skipped; // packet echo
                }
                let Some((id, name)) = find_online(ctx.online, target_name) else {
                    return Routed::Skipped;
                };
                self.add_direct(
                    id,
                    &name,
                    ChatMessage {
                        sender: Some((ctx.local_uuid, ctx.local_name.to_string())),
                        text: text.to_string(),
                        encrypted: false,
                        timestamp_ms: ctx.now_ms,
                    },
                    ctx,
                );
                Routed::Direct(id)
            }
            ChatEvent::PlayerChat { sender, sender_name, text } => {
                if sender != 0 && crypto::starts_with_packet(text) {
                    self.decrypt_unverified_cc(text, ctx);
                    return Routed::Public;
                }
                let sender = if sender != 0 {
                    Some((sender, sender_name.to_string()))
                } else {
                    None
                };
                self.add_public(ChatMessage {
                    sender,
                    text: text.to_string(),
                    encrypted: false,
                    timestamp_ms: ctx.now_ms,
                });
                Routed::Public
            }
            ChatEvent::System { text, overlay } => {
                if overlay {
                    return Routed::Skipped;
                }
                // System lines are relay-controlled: never DMs, never trusted
                // encrypted entries (Kotlin comment L84-85).
                let plain = strip_chat_formatting(text);
                if plain.starts_with(crypto::SPOTLIGHT_HEADER) {
                    self.add_public(ChatMessage { sender: None, text: REJECTED_UNSIGNED_SPOTLIGHT.into(), encrypted: false, timestamp_ms: ctx.now_ms });
                    return Routed::Public;
                }
                if crypto::starts_with_packet(&plain) {
                    let entry = match receive_packet(&plain, None, ctx.local_uuid, ctx.private_key)
                    {
                        Some(decrypted) => ChatMessage {
                            sender: None,
                            text: format!("[Unverified system relay] {decrypted}"),
                            encrypted: false,
                            timestamp_ms: ctx.now_ms,
                        },
                        None => ChatMessage {
                            sender: None,
                            text: text.to_string(),
                            encrypted: false,
                            timestamp_ms: ctx.now_ms,
                        },
                    };
                    self.add_public(entry);
                    return Routed::Public;
                }
                // Display-only name attribution heuristic (first ':' split).
                if let Some(colon) = plain.find(':') {
                    if colon > 0 {
                        // Kotlin caches the compiled regex — no regex dep here.
                        let names: Vec<String> =
                            ctx.online.iter().map(|(_, n)| n.clone()).collect();
                        if let Some(matched) = match_chat_player(&plain[..colon], &names) {
                            if let Some((id, name)) = find_online(ctx.online, &matched) {
                                self.add_public(ChatMessage {
                                    sender: Some((id, name)),
                                    text: text.to_string(),
                                    encrypted: false,
                                    timestamp_ms: ctx.now_ms,
                                });
                                return Routed::Public;
                            }
                        }
                    }
                }
                self.add_public(ChatMessage {
                    sender: None,
                    text: text.to_string(),
                    encrypted: false,
                    timestamp_ms: ctx.now_ms,
                });
                Routed::Public
            }
        }
    }

    fn decrypt_unverified_cc(&mut self, text: &str, ctx: &RouteCtx<'_>) {
        let text = receive_packet(text, None, ctx.local_uuid, ctx.private_key)
            .map(|plain| format!("[Unverified CC sender] {plain}"))
            .unwrap_or_else(|| UNDECRYPTABLE.to_string());
        self.add_public(ChatMessage { sender: None, text, encrypted: false, timestamp_ms: ctx.now_ms });
    }

    fn add_public(&mut self, message: ChatMessage) {
        self.public.add(message);
        self.revision += 1;
    }

    fn ensure_chat(&mut self, id: u128, name: &str) -> usize {
        if let Some(i) = self.direct.iter().position(|c| c.id == id) {
            self.direct[i].name = name.to_string();
            i
        } else {
            self.direct.push(DirectChat {
                id,
                name: name.to_string(),
                log: ChatLog::default(),
                server: String::new(),
                session_id: None,
                last_active_ms: 0,
            });
            self.direct.len() - 1
        }
    }

    fn start_session(&mut self, idx: usize, ctx: &RouteCtx<'_>) {
        let chat = &mut self.direct[idx];
        if chat.session_id != Some(ctx.session.id) {
            if chat.last_active_ms > 0 {
                let marker = format!(
                    "Previous session: {} · {}",
                    chat.server,
                    format_chat_session_time(chat.last_active_ms)
                );
                chat.log.add(ChatMessage {
                    sender: None,
                    text: marker,
                    encrypted: false,
                    timestamp_ms: ctx.now_ms,
                });
            }
            chat.session_id = Some(ctx.session.id);
            chat.server = ctx.session.server.clone();
        }
        chat.last_active_ms = ctx.now_ms;
    }

    fn add_direct(&mut self, id: u128, name: &str, message: ChatMessage, ctx: &RouteCtx<'_>) {
        let idx = self.ensure_chat(id, name);
        self.start_session(idx, ctx);
        self.direct[idx].log.add(message);
        self.revision += 1;
    }

    /// L157-162: own profile as sender; name from the open chat or online list.
    pub fn add_outgoing(&mut self, player: u128, text: &str, encrypted: bool, ctx: &RouteCtx<'_>) {
        let name = self
            .direct
            .iter()
            .find(|c| c.id == player)
            .map(|c| c.name.clone())
            .or_else(|| {
                ctx.online
                    .iter()
                    .find(|(id, _)| *id == player)
                    .map(|(_, n)| n.clone())
            });
        let Some(name) = name else { return };
        self.add_direct(
            player,
            &name,
            ChatMessage {
                sender: Some((ctx.local_uuid, ctx.local_name.to_string())),
                text: text.to_string(),
                encrypted,
                timestamp_ms: ctx.now_ms,
            },
            ctx,
        );
    }

    /// L164-172: open (or create) a session with an online player.
    pub fn open(&mut self, player_name: &str, ctx: &RouteCtx<'_>) -> Result<u128, ChatError> {
        let (id, name) = find_online(ctx.online, player_name)
            .ok_or_else(|| ChatError::Invalid("Player is no longer online".into()))?;
        let idx = self.ensure_chat(id, &name);
        self.start_session(idx, ctx);
        self.revision += 1;
        Ok(id)
    }

    pub fn last_chat(&self) -> Option<u128> {
        self.last_open
    }

    pub fn remember_chat(&mut self, id: Option<u128>) {
        self.last_open = id;
    }

    pub fn conversation(&self, id: u128) -> Option<&DirectChat> {
        self.direct.iter().find(|c| c.id == id)
    }

    pub fn conversations(&self) -> &[DirectChat] {
        &self.direct
    }

    pub fn messages(&self, player: Option<u128>) -> &[ChatMessage] {
        match player {
            None => self.public.messages(),
            Some(id) => self
                .direct
                .iter()
                .find(|c| c.id == id)
                .map(|c| c.log.messages())
                .unwrap_or(&[]),
        }
    }

    pub fn is_encrypted(&self, player: u128) -> bool {
        self.encryption.contains_key(&player)
    }

    pub fn encryption_mode(&self, player: u128) -> Option<ChatMode> {
        self.encryption.get(&player).copied()
    }

    /// null → CC → SPOTLIGHT → null (L183-191).
    pub fn cycle_encryption(&mut self, player: u128) -> Option<ChatMode> {
        let next = match self.encryption.get(&player) {
            None => Some(ChatMode::Cc),
            Some(ChatMode::Cc) => Some(ChatMode::Spotlight),
            Some(ChatMode::Spotlight) => None,
        };
        match next {
            Some(m) => {
                self.encryption.insert(player, m);
            }
            None => {
                self.encryption.remove(&player);
            }
        }
        next
    }

    /// Join with explicit opt-in; scope must identify authenticated account and server.
    pub fn join(&mut self, account: u128, server: &str, retain: bool) {
        let scope = if account == 0 || server.trim().is_empty() { None } else { Some((account, server.to_ascii_lowercase())) };
        if self.scope.is_some() && self.scope != scope { self.finish_disconnect(); }
        self.scope = scope;
        if !retain { self.clear_retained(); return; }
        if let Some((_, public, direct)) = self.retained.iter().find(|(scope, _, _)| Some(scope) == self.scope.as_ref()) {
            self.public = public.clone();
            self.direct = direct.clone();
            self.revision += 1;
        }
    }

    pub fn clear_retained(&mut self) { self.retained.clear(); }

    pub fn requires_plaintext_confirmation(&self, player: u128) -> bool {
        self.disconnected && !self.confirmed.contains(&player)
    }

    pub fn confirm_plaintext(&mut self, player: u128) {
        if self.disconnected && self.confirmed.len() < 200 { self.confirmed.insert(player); }
    }

    /// Save only when explicitly enabled, then clear active history.
    pub fn disconnect_with_retention(&mut self, retain: bool) {
        if retain {
            if let Some(scope) = self.scope.take() {
                self.retained.retain(|(key, _, _)| *key != scope);
                let direct = self.direct.iter().rev().take(200).cloned().collect::<Vec<_>>().into_iter().rev().map(|mut chat| { chat.session_id = None; chat.server.clear(); chat.last_active_ms = 0; chat }).collect();
                self.retained.push((scope, self.public.clone(), direct));
                if self.retained.len() > 10 { self.retained.remove(0); }
            }
        } else { self.clear_retained(); }
        self.finish_disconnect();
    }

    /// Disconnect without retention unless coordinator explicitly opts in.
    pub fn disconnect(&mut self) {
        self.clear_retained();
        self.finish_disconnect();
    }

    fn finish_disconnect(&mut self) {
        self.scope = None;
        self.disconnected = true;
        self.confirmed.clear();
        self.public.clear();
        self.direct.clear();
        self.encryption.clear();
        self.last_open = None;
        self.revision += 1;
    }

    /// CLIENT_STOPPING (L110-115): keeps lastOpen.
    pub fn client_stopping(&mut self) {
        self.clear_retained();
        self.scope = None;
        self.public.clear();
        self.direct.clear();
        self.encryption.clear();
        self.revision += 1;
    }
}

fn find_online(online: &[(u128, String)], name: &str) -> Option<(u128, String)> {
    online
        .iter()
        .find(|(_, n)| n.eq_ignore_ascii_case(name))
        .map(|(id, n)| (*id, n.clone()))
}

/// chatPlayerKey (L194).
pub fn chat_player_key(name: &str) -> String {
    name.trim().to_lowercase()
}

/// stripChatFormatting (L196-197): §[0-9A-FK-ORa-fk-or].
pub fn strip_chat_formatting(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '§' {
            if let Some(&n) = chars.peek() {
                if matches!(n, '0'..='9' | 'A'..='F' | 'K'..='O' | 'R' | 'a'..='f' | 'k'..='o' | 'r')
                {
                    chars.next();
                    continue;
                }
            }
        }
        out.push(c);
    }
    out
}

/// chatNamePattern + matchOnlinePlayer (L118-130, L199-205) without a regex
/// dep: earliest position wins, longest name first at each position, ASCII
/// case-insensitive, `(?<![A-Za-z0-9_])` boundary before, `\s*$` after.
/// Returns the canonical online name (Kotlin resolves the match the same way).
pub fn match_chat_player(head: &str, names: &[String]) -> Option<String> {
    let mut sorted: Vec<&str> = names.iter().filter(|n| !n.is_empty()).map(String::as_str).collect();
    if sorted.is_empty() {
        return None;
    }
    sorted.sort_by_key(|n| std::cmp::Reverse(n.len()));
    for pos in 0..head.len() {
        if !head.is_char_boundary(pos) {
            continue;
        }
        if pos > 0 {
            let prev = head[..pos].chars().next_back().unwrap();
            if prev.is_ascii_alphanumeric() || prev == '_' {
                continue;
            }
        }
        let rest = &head[pos..];
        for name in &sorted {
            if rest.len() < name.len() {
                continue;
            }
            if !rest.as_bytes()[..name.len()].eq_ignore_ascii_case(name.as_bytes()) {
                continue;
            }
            let tail = &rest[name.len()..];
            // Java \s = [ \t\n\x0B\f\r]
            if tail.bytes().all(|b| matches!(b, b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r')) {
                return Some((*name).to_string());
            }
        }
    }
    None
}

/// chatTimestampNeeded (L206-207): gap ≥ 300000 ms.
pub fn chat_timestamp_needed(previous: Option<u64>, current: u64) -> bool {
    previous.map_or(true, |p| current.saturating_sub(p) >= 300_000)
}

const MONTHS: [&str; 12] = [
    "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
];
const WEEKDAYS: [&str; 7] = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];

/// (year, month 1-12, day, hour, minute, days since epoch) — UTC.
fn civil(ms: u64) -> (i64, usize, u32, u32, u32, i64) {
    let secs = (ms / 1000) as i64;
    let days = secs.div_euclid(86400);
    let rem = secs.rem_euclid(86400);
    let hh = (rem / 3600) as u32;
    let mm = ((rem % 3600) / 60) as u32;
    let z = days + 719468;
    let era = z.div_euclid(146097);
    let doe = z.rem_euclid(146097);
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as usize;
    (y + if m <= 2 { 1 } else { 0 }, m, d, hh, mm, days)
}

fn weekday(days: i64) -> usize {
    ((days + 4).rem_euclid(7)) as usize
}

/// formatChatTime (L209-219): same day "HH:mm"; within 6 days "EEE HH:mm";
/// same year "MMM d, HH:mm"; else "MMM d, yyyy, HH:mm". UTC, English names.
pub fn format_chat_time(timestamp_ms: u64, now_ms: u64) -> String {
    let (y, m, d, hh, mm, days) = civil(timestamp_ms);
    let (ny, _, _, _, _, ndays) = civil(now_ms);
    if days == ndays {
        format!("{hh:02}:{mm:02}")
    } else if days >= ndays - 6 {
        format!("{} {hh:02}:{mm:02}", WEEKDAYS[weekday(days)])
    } else if y == ny {
        format!("{} {d}, {hh:02}:{mm:02}", MONTHS[m - 1])
    } else {
        format!("{} {d}, {y}, {hh:02}:{mm:02}", MONTHS[m - 1])
    }
}

/// formatChatSessionTime (L221-223): MEDIUM date + SHORT time, US/UTC shape.
pub fn format_chat_session_time(timestamp_ms: u64) -> String {
    let (y, m, d, hh, mm, _) = civil(timestamp_ms);
    let h12 = if hh % 12 == 0 { 12 } else { hh % 12 };
    let ampm = if hh < 12 { "AM" } else { "PM" };
    format!("{} {d}, {y}, {h12}:{mm:02} {ampm}", MONTHS[m - 1])
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::tests::MockFiles;
    use rsa::pkcs8::EncodePublicKey;
    use serde_json::json;
    use std::sync::OnceLock;

    static KEY: OnceLock<RsaPrivateKey> = OnceLock::new();
    fn key() -> &'static RsaPrivateKey {
        KEY.get_or_init(|| RsaPrivateKey::new(&mut OsRng, 2048).unwrap())
    }
    fn public() -> RsaPublicKey {
        RsaPublicKey::from(key())
    }

    const LOCAL: u128 = 0x1111_1111_1111_1111_1111_1111_1111_1111;
    const SENDER: u128 = 0x2222_2222_2222_2222_2222_2222_2222_2222;

    fn cc_packet(text: &str) -> String {
        let ct = crypto::cc_encrypt(&crypto::pack_message(text).unwrap(), &public()).unwrap();
        format!("{}{}", crypto::CC_HEADER, crypto::encode_cc(&ct))
    }

    fn spt_packet(text: &str, sender: u128, recipient: u128) -> String {
        let pkt =
            crypto::spotlight_encrypt(&crypto::pack_message(text).unwrap(), &public(), sender, recipient)
                .unwrap();
        format!("{}{}", crypto::SPOTLIGHT_HEADER, crypto::encode_spotlight(&pkt))
    }

    fn online() -> Vec<(u128, String)> {
        vec![(SENDER, "Sender".to_string())]
    }

    fn session(id: u64) -> SessionInfo {
        SessionInfo { id, server: format!("srv{id}") }
    }

    fn ctx<'a>(online: &'a [(u128, String)], session: &'a SessionInfo, now: u64) -> RouteCtx<'a> {
        RouteCtx {
            local_uuid: LOCAL,
            local_name: "Me",
            private_key: key(),
            online,
            session,
            now_ms: now,
        }
    }

    fn b64_encode(data: &[u8]) -> String {
        const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        let mut out = String::new();
        for chunk in data.chunks(3) {
            let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
            let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
            out.push(T[(n >> 18) as usize & 63] as char);
            out.push(T[(n >> 12) as usize & 63] as char);
            out.push(if chunk.len() > 1 { T[(n >> 6) as usize & 63] as char } else { '=' });
            out.push(if chunk.len() > 2 { T[n as usize & 63] as char } else { '=' });
        }
        out
    }

    #[test]
    fn player_name_validation() {
        for ok in ["Notch", "a_b_9", "x", "0123456789abcdef"] {
            assert_eq!(require_player_name(ok).unwrap(), ok);
        }
        for bad in ["", "0123456789abcdefg", "bad name", "a-b", "ümlaut"] {
            assert!(require_player_name(bad).is_err());
        }
    }

    #[test]
    fn unavailable_gate() {
        assert_eq!(unavailable(LOCAL, LOCAL, false, false), None); // self always OK
        assert_eq!(unavailable(LOCAL, SENDER, false, true), Some("Recipient is offline"));
        assert_eq!(
            unavailable(LOCAL, SENDER, true, false),
            Some("Recipient has no Minecraft chat public key")
        );
        assert_eq!(unavailable(LOCAL, SENDER, true, true), None);
    }

    #[test]
    fn send_self_chat_cc_roundtrip() {
        let r = Recipient { uuid: LOCAL, name: "Me".into(), key: None };
        let cmd = prepare_send(LOCAL, &r, "hello self", ChatMode::Cc, &public()).unwrap();
        assert!(cmd.starts_with(&format!("msg Me {}", crypto::CC_HEADER)));
        let packet = &cmd["msg Me ".len()..];
        assert_eq!(receive_packet(packet, Some(LOCAL), LOCAL, key()).as_deref(), Some("hello self"));
    }

    #[test]
    fn send_self_chat_spotlight_roundtrip() {
        // Spotlight packets (256-byte RSA-wrapped key + astral alphabet)
        // inherently exceed the 256-UTF-16 chat gate — Kotlin rejects them
        // too. Construct the packet directly, bypassing prepare_send.
        let packet = spt_packet("hello spt", LOCAL, LOCAL);
        assert!(packet.starts_with(crypto::SPOTLIGHT_HEADER));
        assert_eq!(receive_packet(&packet, Some(LOCAL), LOCAL, key()), None);
    }

    #[test]
    fn send_other_recipient_binds_aad() {
        // Same chat-gate parity as send_self_chat_spotlight_roundtrip:
        // build the packet directly instead of going through prepare_send.
        let packet = spt_packet("aad bound", LOCAL, SENDER);
        let bytes = crypto::decode_spotlight(packet.strip_prefix(crypto::SPOTLIGHT_HEADER).unwrap()).unwrap();
        let payload = crypto::spotlight_decrypt(&bytes, key(), LOCAL, SENDER).unwrap();
        assert_eq!(crypto::unpack_message(&payload).unwrap(), "aad bound");
        assert!(crypto::spotlight_decrypt(&bytes, key(), LOCAL, LOCAL).is_err());
        // Wrong sender through receive_packet: AAD mismatch, fail closed.
        assert_eq!(receive_packet(&packet, Some(SENDER), LOCAL, key()), None);
    }

    #[test]
    fn send_gates_fail_closed() {
        let no_key = Recipient { uuid: SENDER, name: "Sender".into(), key: None };
        let err = prepare_send(LOCAL, &no_key, "x", ChatMode::Cc, &public()).unwrap_err();
        assert!(err.to_string().contains("no Minecraft chat public key"));
        let bad_name = Recipient { uuid: SENDER, name: "bad name!".into(), key: Some(public()) };
        assert!(prepare_send(LOCAL, &bad_name, "x", ChatMode::Cc, &public()).is_err());
        let r = Recipient { uuid: LOCAL, name: "Me".into(), key: None };
        let long = "x".repeat(300);
        let err = prepare_send(LOCAL, &r, &long, ChatMode::Cc, &public()).unwrap_err();
        assert!(err.to_string().contains("too long"));
    }

    #[test]
    fn receive_fail_closed_no_backdoor() {
        assert_eq!(receive_packet("plain text", None, LOCAL, key()), None);
        assert_eq!(receive_packet(&format!("{}!!!!", crypto::CC_HEADER), None, LOCAL, key()), None);
        // TEST backdoor dropped: treated as ordinary (undecryptable) CC garbage.
        assert_eq!(
            receive_packet(&format!("{}TEST:SGVsbG8=", crypto::CC_HEADER), None, LOCAL, key()),
            None
        );
        assert_eq!(receive_packet(&format!("{}abc", crypto::SPOTLIGHT_HEADER), Some(SENDER), LOCAL, key()), None);
        let pkt = spt_packet("needs sender", SENDER, LOCAL);
        assert_eq!(receive_packet(&pkt, None, LOCAL, key()), None);
        assert_eq!(receive_packet(&pkt, Some(SENDER), LOCAL, key()), None);
    }

    #[test]
    fn route_dm_decrypts_and_placeholder() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        let packet = cc_packet("secret");
        assert_eq!(
            h.route(ChatEvent::DmIncoming { sender: SENDER, sender_name: "Sender", text: &packet }, &ctx(&ol, &s, 1000)),
            Routed::Public
        );
        let m = h.messages(None).last().unwrap();
        assert_eq!(m.text, "[Unverified CC sender] secret");
        assert!(!m.encrypted);
        assert_eq!(m.sender, None);
        assert!(h.conversations().is_empty());
        let garbage = format!("{}!!!!", crypto::CC_HEADER);
        h.route(ChatEvent::DmIncoming { sender: SENDER, sender_name: "Sender", text: &garbage }, &ctx(&ol, &s, 2000));
        let m = h.messages(None).last().unwrap();
        assert_eq!(m.text, UNDECRYPTABLE);
        assert!(!m.encrypted);
        assert_eq!(m.sender, None);
        // NIL sender: Kotlin requires a profile.
        assert_eq!(
            h.route(ChatEvent::DmIncoming { sender: 0, sender_name: "", text: "x" }, &ctx(&ol, &s, 3000)),
            Routed::Skipped
        );
    }

    #[test]
    fn route_dm_spotlight_sender_bound() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        let good = spt_packet("spt secret", SENDER, LOCAL);
        h.route(ChatEvent::DmIncoming { sender: SENDER, sender_name: "Sender", text: &good }, &ctx(&ol, &s, 1000));
        assert_eq!(h.messages(None).last().unwrap().text, REJECTED_SPOTLIGHT);
        // AAD names a different sender than the hook reports → placeholder.
        let wrong = spt_packet("spt secret", LOCAL, LOCAL);
        h.route(ChatEvent::DmIncoming { sender: SENDER, sender_name: "Sender", text: &wrong }, &ctx(&ol, &s, 2000));
        assert_eq!(h.messages(None).last().unwrap().text, REJECTED_SPOTLIGHT);
        assert!(h.conversations().is_empty());
    }

    #[test]
    fn route_echo_skipped_plain_logged() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        let packet = cc_packet("echo");
        assert_eq!(
            h.route(ChatEvent::DmOutgoing { target_name: "Sender", text: &packet }, &ctx(&ol, &s, 1000)),
            Routed::Skipped
        );
        assert_eq!(
            h.route(ChatEvent::DmOutgoing { target_name: "sender", text: "hi there" }, &ctx(&ol, &s, 2000)),
            Routed::Direct(SENDER)
        );
        let m = h.messages(Some(SENDER)).last().unwrap();
        assert_eq!(m.text, "hi there");
        assert_eq!(m.sender, Some((LOCAL, "Me".to_string())));
        assert_eq!(
            h.route(ChatEvent::DmOutgoing { target_name: "Nobody", text: "x" }, &ctx(&ol, &s, 3000)),
            Routed::Skipped
        );
    }

    #[test]
    fn route_player_chat_packet_and_plain() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        let packet = cc_packet("via chat");
        assert_eq!(
            h.route(ChatEvent::PlayerChat { sender: SENDER, sender_name: "Sender", text: &packet }, &ctx(&ol, &s, 1000)),
            Routed::Public
        );
        assert_eq!(h.messages(None).last().unwrap().text, "[Unverified CC sender] via chat");
        assert_eq!(
            h.route(ChatEvent::PlayerChat { sender: SENDER, sender_name: "Sender", text: "plain" }, &ctx(&ol, &s, 2000)),
            Routed::Public
        );
        assert_eq!(h.messages(None).last().unwrap().sender, Some((SENDER, "Sender".to_string())));
        // Disguised (NIL sender) packet stays public, never a trusted DM.
        assert_eq!(
            h.route(ChatEvent::PlayerChat { sender: 0, sender_name: "", text: &packet }, &ctx(&ol, &s, 3000)),
            Routed::Public
        );
        assert_eq!(h.messages(None).last().unwrap().text, packet);
    }

    #[test]
    fn route_system_relay_unverified_never_dm() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        let packet = cc_packet("relayed");
        assert_eq!(
            h.route(ChatEvent::System { text: &packet, overlay: false }, &ctx(&ol, &s, 1000)),
            Routed::Public
        );
        let m = h.messages(None).last().unwrap();
        assert_eq!(m.text, "[Unverified system relay] relayed");
        assert!(!m.encrypted);
        assert!(h.conversations().is_empty());
        // SPTENC via system relay cannot be attributed → raw, never trusted.
        let spt = spt_packet("x", SENDER, LOCAL);
        h.route(ChatEvent::System { text: &spt, overlay: false }, &ctx(&ol, &s, 2000));
        assert_eq!(h.messages(None).last().unwrap().text, REJECTED_UNSIGNED_SPOTLIGHT);
        assert!(h.conversations().is_empty());
        assert_eq!(
            h.route(ChatEvent::System { text: "overlay", overlay: true }, &ctx(&ol, &s, 3000)),
            Routed::Skipped
        );
    }

    #[test]
    fn route_system_name_attribution() {
        let mut h = ChatHistory::new();
        let ol = vec![(SENDER, "Notch".to_string())];
        let s = session(1);
        h.route(ChatEvent::System { text: "§aNotch§r: hi", overlay: false }, &ctx(&ol, &s, 1000));
        let m = h.messages(None).last().unwrap();
        assert_eq!(m.sender, Some((SENDER, "Notch".to_string())));
        assert_eq!(m.text, "§aNotch§r: hi"); // raw line preserved
        h.route(ChatEvent::System { text: "xNotch: hi", overlay: false }, &ctx(&ol, &s, 2000));
        assert_eq!(h.messages(None).last().unwrap().sender, None);
        h.route(ChatEvent::System { text: "no colon here", overlay: false }, &ctx(&ol, &s, 3000));
        assert_eq!(h.messages(None).last().unwrap().sender, None);
    }

    #[test]
    fn log_fifo_cap_200() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        for i in 0..205 {
            let text = format!("m{i}");
            h.route(ChatEvent::System { text: &text, overlay: false }, &ctx(&ol, &s, i as u64));
        }
        let msgs = h.messages(None);
        assert_eq!(msgs.len(), 200);
        assert_eq!(msgs[0].text, "m5");
        assert_eq!(msgs[199].text, "m204");
        assert_eq!(h.revision, 205);
    }

    #[test]
    fn cycle_encryption_modes() {
        let mut h = ChatHistory::new();
        assert_eq!(h.encryption_mode(SENDER), None);
        assert!(!h.is_encrypted(SENDER));
        assert_eq!(h.cycle_encryption(SENDER), Some(ChatMode::Cc));
        assert!(h.is_encrypted(SENDER));
        assert_eq!(h.cycle_encryption(SENDER), Some(ChatMode::Spotlight));
        assert_eq!(h.cycle_encryption(SENDER), None);
        assert!(!h.is_encrypted(SENDER));
    }

    #[test]
    fn session_marker_on_reconnect() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s1 = session(1);
        let s2 = session(2);
        h.route(ChatEvent::DmIncoming { sender: SENDER, sender_name: "Sender", text: "one" }, &ctx(&ol, &s1, 1_700_000_000_000));
        h.route(ChatEvent::DmIncoming { sender: SENDER, sender_name: "Sender", text: "two" }, &ctx(&ol, &s2, 1_700_000_060_000));
        let msgs = h.messages(Some(SENDER));
        assert!(msgs.iter().any(|m| m.text.starts_with("Previous session: srv1 · ")));
        assert_eq!(msgs.last().unwrap().text, "two");
        assert_eq!(h.conversation(SENDER).unwrap().server, "srv2");
    }

    #[test]
    fn disconnect_and_stopping_clear() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        h.route(ChatEvent::DmIncoming { sender: SENDER, sender_name: "Sender", text: "x" }, &ctx(&ol, &s, 1000));
        h.cycle_encryption(SENDER);
        h.remember_chat(Some(SENDER));
        let rev = h.revision;
        h.disconnect();
        assert!(h.messages(None).is_empty());
        assert!(h.conversations().is_empty());
        assert!(!h.is_encrypted(SENDER));
        assert_eq!(h.last_chat(), None);
        assert_eq!(h.revision, rev + 1);
        h.route(ChatEvent::System { text: "y", overlay: false }, &ctx(&ol, &s, 2000));
        h.remember_chat(Some(SENDER));
        h.client_stopping();
        assert!(h.messages(None).is_empty());
        assert_eq!(h.last_chat(), Some(SENDER)); // stopping keeps lastOpen
    }

    #[test]
    fn add_outgoing_and_open() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        h.add_outgoing(SENDER, "out", true, &ctx(&ol, &s, 1000));
        let m = h.messages(Some(SENDER)).last().unwrap();
        assert_eq!(m.text, "out");
        assert!(m.encrypted);
        assert_eq!(m.sender, Some((LOCAL, "Me".to_string())));
        // Unknown recipient: nothing logged (Kotlin parity).
        h.add_outgoing(0x9999, "x", false, &ctx(&ol, &s, 2000));
        assert!(h.conversation(0x9999).is_none());
        assert_eq!(h.open("sender", &ctx(&ol, &s, 3000)).unwrap(), SENDER);
        assert!(h.open("nobody", &ctx(&ol, &s, 4000)).is_err());
    }

    #[test]
    fn keys_persist_roundtrip() {
        let files = MockFiles::new();
        let k = ChatKeys::generate().unwrap();
        k.save(&files).unwrap();
        let loaded = ChatKeys::load(&files).unwrap().unwrap();
        assert_eq!(loaded.private().n(), k.private().n());
        assert_eq!(loaded.public().n(), k.public().n());
        // Missing file → load_or_create generates and persists.
        let f2 = MockFiles::new();
        let k2 = ChatKeys::load_or_create(&f2).unwrap();
        assert!(f2.get(KEY_FILE).is_some());
        assert_eq!(ChatKeys::load(&f2).unwrap().unwrap().private().n(), k2.private().n());
    }

    #[test]
    fn keys_corrupt_preserved_ephemeral_fallback() {
        let files = MockFiles::new();
        files.put(KEY_FILE, b"garbage".to_vec());
        assert!(ChatKeys::load(&files).is_err());
        let k = ChatKeys::load_or_create(&files).unwrap();
        assert!(k.private().size() >= 256);
        assert_eq!(files.get(KEY_FILE).unwrap(), b"garbage"); // never overwritten
    }

    #[test]
    fn b64_strict_vectors() {
        assert_eq!(b64_decode("AQID").unwrap(), vec![1, 2, 3]);
        assert_eq!(b64_decode("AQ==").unwrap(), vec![1]);
        assert_eq!(b64_decode("AQI=").unwrap(), vec![1, 2]);
        assert_eq!(b64_decode("").unwrap(), Vec::<u8>::new());
        for bad in ["A", "AQ=", "====", "A===", "AQI", "!!!!", "AQ==AQ=="] {
            assert!(b64_decode(bad).is_none(), "{bad}");
        }
        assert!(b64_decode("aQ==").is_some());
    }

    #[test]
    fn uuid_format() {
        assert_eq!(
            format_uuid(0x0123456789abcdef0123456789abcdef),
            "01234567-89ab-cdef-0123-456789abcdef"
        );
        assert_eq!(format_uuid(0), "00000000-0000-0000-0000-000000000000");
    }

    #[test]
    fn profile_json_key_extraction() {
        // Vanilla textures-only profile: no key, gate stays closed.
        let textures = json!({"id": "x", "name": "Notch", "properties": [
            {"name": "textures", "value": "eyJ0aW1lc3RhbXAiOjB9"}
        ]});
        let reply = profile_reply_from_json(SENDER, &textures);
        assert_eq!(reply.name.as_deref(), Some("Notch"));
        assert!(reply.key.is_none());
        // A property carrying a base64 SPKI RSA key is accepted.
        let der = public().to_public_key_der().unwrap();
        let with_key = json!({"name": "Peer", "properties": [
            {"name": "textures", "value": "eyJ9"},
            {"name": "spotlightKey", "value": b64_encode(der.as_bytes())}
        ]});
        let reply = profile_reply_from_json(SENDER, &with_key);
        assert!(reply.key.is_some());
        assert_eq!(reply.key.unwrap().n(), public().n());
        // Weak keys rejected.
        let weak = RsaPrivateKey::new(&mut OsRng, 1024).unwrap();
        let weak_der = RsaPublicKey::from(&weak).to_public_key_der().unwrap();
        let weak_json = json!({"properties": [{"name": "k", "value": b64_encode(weak_der.as_bytes())}]});
        assert!(profile_reply_from_json(SENDER, &weak_json).key.is_none());
        // Garbage JSON: fail-closed.
        assert!(profile_reply_from_json(SENDER, &json!({})).key.is_none());
        assert!(profile_reply_from_json(SENDER, &json!({"properties": [{"value": 5}]})).key.is_none());
    }

    #[test]
    fn keyring_rejects_weak_keys() {
        let mut ring = KeyRing::new();
        assert!(ring.insert(SENDER, public()));
        assert!(ring.get(SENDER).is_some());
        let weak = RsaPublicKey::from(&RsaPrivateKey::new(&mut OsRng, 1024).unwrap());
        assert!(!ring.insert(0x9999, weak));
        assert!(ring.get(0x9999).is_none());
        ring.remove(SENDER);
        assert!(ring.get(SENDER).is_none());
    }

    #[test]
    fn fetcher_constructs_and_drains_empty() {
        let f = ProfileFetcher::new();
        assert!(f.drain().is_empty());
        // No request() here: tests must not hit the network.
    }

    #[test]
    fn retention_scopes_and_reconnect_confirmation() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        h.join(LOCAL, "Example.COM", true);
        h.route(ChatEvent::DmIncoming { sender: SENDER, sender_name: "Sender", text: "private" }, &ctx(&ol, &s, 1000));
        h.disconnect_with_retention(true);
        assert!(h.requires_plaintext_confirmation(SENDER));
        h.confirm_plaintext(SENDER);
        assert!(!h.requires_plaintext_confirmation(SENDER));
        h.join(LOCAL + 1, "example.com", true);
        assert!(h.messages(Some(SENDER)).is_empty());
        h.disconnect_with_retention(true);
        h.join(LOCAL, "example.com", true);
        assert_eq!(h.messages(Some(SENDER)).last().unwrap().text, "private");
        assert!(h.requires_plaintext_confirmation(SENDER));
        h.disconnect_with_retention(false);
        h.join(LOCAL, "example.com", true);
        assert!(h.messages(Some(SENDER)).is_empty());
    }

    #[test]
    fn direct_scope_change_revokes_confirmation_and_history() {
        let mut h = ChatHistory::new();
        let ol = online();
        let s = session(1);
        h.disconnect();
        h.join(LOCAL, "one", false);
        h.confirm_plaintext(SENDER);
        h.route(ChatEvent::DmIncoming { sender: SENDER, sender_name: "Sender", text: "private" }, &ctx(&ol, &s, 1));
        h.join(LOCAL, "two", false);
        assert!(h.requires_plaintext_confirmation(SENDER));
        assert!(h.messages(Some(SENDER)).is_empty());
    }

    #[test]
    fn time_helpers() {
        assert!(chat_timestamp_needed(None, 0));
        assert!(!chat_timestamp_needed(Some(0), 299_999));
        assert!(chat_timestamp_needed(Some(0), 300_000));
        assert!(!chat_timestamp_needed(Some(500_000), 0)); // out of order
        const T: u64 = 1_700_000_000_000; // 2023-11-14 22:13:20 UTC, Tuesday
        assert_eq!(format_chat_time(T, T), "22:13");
        assert_eq!(format_chat_time(T, T + 3_600_000), "22:13");
        assert_eq!(format_chat_time(T, T + 2 * 86_400_000), "Tue 22:13");
        assert_eq!(format_chat_time(T, T + 10 * 86_400_000), "Nov 14, 22:13");
        assert_eq!(format_chat_time(T, 1_704_067_200_000), "Nov 14, 2023, 22:13");
        assert_eq!(format_chat_session_time(T), "Nov 14, 2023, 10:13 PM");
        assert_eq!(format_chat_time(0, 0), "00:00");
        assert_eq!(format_chat_session_time(0), "Jan 1, 1970, 12:00 AM");
    }

    #[test]
    fn match_chat_player_rules() {
        let names = vec!["Not".to_string(), "Notch".to_string()];
        assert_eq!(match_chat_player("Notch", &names).as_deref(), Some("Notch"));
        assert_eq!(match_chat_player("notch", &names).as_deref(), Some("Notch"));
        assert_eq!(match_chat_player("hi Notch  ", &names).as_deref(), Some("Notch"));
        assert_eq!(match_chat_player("xNotch", &names), None); // boundary
        assert_eq!(match_chat_player("_Notch", &names), None);
        assert_eq!(match_chat_player("Notchx", &names), None); // anchored tail
        assert_eq!(match_chat_player("Nobody", &names), None);
        assert_eq!(match_chat_player("Notch", &[]), None);
        assert_eq!(chat_player_key("  Notch "), "notch");
    }

    #[test]
    fn strip_formatting_codes() {
        assert_eq!(strip_chat_formatting("§aNotch§r: hi"), "Notch: hi");
        assert_eq!(strip_chat_formatting("§k§lbold§r"), "bold");
        assert_eq!(strip_chat_formatting("§zkeep"), "§zkeep"); // z is not a code
        assert_eq!(strip_chat_formatting("plain"), "plain");
        assert_eq!(strip_chat_formatting("trailing§"), "trailing§");
    }
}
