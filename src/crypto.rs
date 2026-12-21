//! EncryptedChat wire protocol — port of platform/EncryptedChat.kt (315 lines,
//! LGPL-3.0-or-later, adapted from Earthcomputer ClientCommands C2C).
//!
//! Both modes are fail-closed: any malformed/tampered/truncated input is an
//! error, never plaintext. The TEST-header dev backdoor is deliberately NOT
//! ported (plan rule: drop VisualPing testing entirely).
//!
//! - CC: header `CC\u{0395}NC:` (third char GREEK CAPITAL EPSILON, UTF-8 CE 95),
//!   gzip(payload) → 245-byte chunks → RSA PKCS#1 v1.5 → concatenated
//!   modulus-sized blocks; sparse BaseUTF8 wire alphabet.
//! - Spotlight: header `SPTENC:`, AES-256-GCM payload (AAD = 0x01 || sender
//!   UUID || recipient UUID, 16B big-endian each), session key wrapped with
//!   RSA-OAEP-SHA256 (MGF1-SHA256, empty label); injective wire alphabet.
//!
//! Deviations (documented per plan):
//! - No flate2 in the locked deps: the gzip writer emits stored (uncompressed)
//!   deflate blocks — valid gzip any inflater (Java GZIPInputStream) accepts;
//!   the reader implements full inflate (stored/fixed/dynamic Huffman).
//!   lock ever admits it (wire stays compatible either way).
//! - cc_decrypt rejects a trailing partial block (Kotlin silently truncates).
//! - unpack_message rejects invalid UTF-8 (Java decodes with U+FFFD replacement).
//! - Single gzip member only; bytes after the trailer are rejected.

use aes_gcm::aead::consts::U12;
use aes_gcm::aead::{Aead, AeadCore, KeyInit, OsRng, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use rsa::traits::PublicKeyParts;
use rsa::{Oaep, Pkcs1v15Encrypt, RsaPrivateKey, RsaPublicKey};
use sha2::Sha256;

/// CC packet header. The third char is GREEK CAPITAL EPSILON U+0395, not Latin
/// E — ClientCommands wire compatibility depends on the exact bytes.
pub const CC_HEADER: &str = "CC\u{0395}NC:";
pub const SPOTLIGHT_HEADER: &str = "SPTENC:";
/// packMessage text limit (UTF-8 bytes).
pub const MAX_TEXT_BYTES: usize = 32767;
/// MAX_DECOMPRESSED: ungzip output cap.
pub const MAX_DECOMPRESSED: usize = 65536;
/// SharedConstants.MAX_CHAT_LENGTH; commands must be strictly shorter, measured
/// in UTF-16 code units like Java String.length.
pub const MAX_CHAT_UTF16: usize = 256;
/// CC chunk size before PKCS#1 v1.5 (2048-bit key: 256 - 11 = 245).
const CC_CHUNK: usize = 245;
const MAX_WRAPPED_KEY: usize = 512;

#[derive(Debug)]
pub enum CryptoError {
    Invalid(String),
    Rsa(rsa::Error),
    Aead(aes_gcm::Error),
}

impl std::fmt::Display for CryptoError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            CryptoError::Invalid(m) => f.write_str(m),
            CryptoError::Rsa(e) => write!(f, "RSA failure: {e}"),
            CryptoError::Aead(e) => write!(f, "AES-GCM failure: {e}"),
        }
    }
}

impl std::error::Error for CryptoError {}

impl From<rsa::Error> for CryptoError {
    fn from(e: rsa::Error) -> Self {
        CryptoError::Rsa(e)
    }
}

impl From<aes_gcm::Error> for CryptoError {
    fn from(e: aes_gcm::Error) -> Self {
        CryptoError::Aead(e)
    }
}

fn invalid(msg: &str) -> CryptoError {
    CryptoError::Invalid(msg.to_string())
}

pub fn starts_with_packet(text: &str) -> bool {
    text.starts_with(CC_HEADER) || text.starts_with(SPOTLIGHT_HEADER)
}

// ---------------------------------------------------------------------------
// Message packing: 0x00 packet id + VarInt(len) + UTF-8 text (L108-134)
// ---------------------------------------------------------------------------

fn write_varint(out: &mut Vec<u8>, mut value: u32) {
    loop {
        let byte = (value & 127) as u8;
        value >>= 7;
        out.push(if value != 0 { byte | 128 } else { byte });
        if value == 0 {
            break;
        }
    }
}

fn read_varint(bytes: &[u8], pos: &mut usize) -> Result<u32, CryptoError> {
    let mut value = 0u32;
    for shift in (0..=28).step_by(7) {
        let next = *bytes
            .get(*pos)
            .ok_or_else(|| invalid("Truncated VarInt"))?;
        *pos += 1;
        // wrapping_shl mirrors Kotlin Int shl (5th byte may overflow; the
        // length range check below rejects such garbage either way).
        value |= (next as u32 & 127).wrapping_shl(shift);
        if next & 128 == 0 {
            return Ok(value);
        }
    }
    Err(invalid("VarInt too long"))
}

pub fn pack_message(text: &str) -> Result<Vec<u8>, CryptoError> {
    let bytes = text.as_bytes();
    if bytes.len() > MAX_TEXT_BYTES {
        return Err(invalid("Message exceeds C2C protocol limit"));
    }
    let mut out = Vec::with_capacity(bytes.len() + 6);
    out.push(0);
    write_varint(&mut out, bytes.len() as u32);
    out.extend_from_slice(bytes);
    Ok(out)
}

pub fn unpack_message(bytes: &[u8]) -> Result<String, CryptoError> {
    let mut pos = 0usize;
    if read_varint(bytes, &mut pos)? != 0 {
        return Err(invalid("Not a ClientCommands message packet"));
    }
    let length = read_varint(bytes, &mut pos)? as usize;
    if length > MAX_TEXT_BYTES || length != bytes.len() - pos {
        return Err(invalid("Invalid message length"));
    }
    // Fail-closed deviation: Java String(bytes, UTF_8) replaces invalid bytes
    // with U+FFFD; we reject them (honest senders always emit valid UTF-8).
    String::from_utf8(bytes[pos..].to_vec()).map_err(|_| invalid("Invalid UTF-8 in message"))
}

// ---------------------------------------------------------------------------
// Wire alphabets (L218-286): little-endian 20-bit groups, value + 34, mapped
// ---------------------------------------------------------------------------

/// ClientCommands BaseUTF8 map: avoids § (167) and DEL (127), skips surrogates.
fn cc_map(point: u32) -> u32 {
    if point < 0xD800 {
        match point {
            167 => 32,
            127 => 33,
            _ => point,
        }
    } else {
        point + 0x800
    }
}

fn cc_unmap(point: u32) -> u32 {
    if point < 0xD800 {
        match point {
            32 => 167,
            33 => 127,
            _ => point,
        }
    } else {
        point - 0x800
    }
}

/// Spotlight map: injective, emitted code points never 127/167/surrogates.
fn spotlight_map(point: u32) -> u32 {
    let mut p = point + 1;
    if p >= 127 {
        p += 1;
    }
    if p >= 167 {
        p += 1;
    }
    if p >= 0xD800 {
        p += 0x800;
    }
    p
}

fn spotlight_unmap(point: u32) -> u32 {
    let mut p = point;
    if p >= 0xE000 {
        p -= 0x800;
    }
    if p >= 168 {
        p -= 1;
    }
    if p >= 128 {
        p -= 1;
    }
    // wrapping mirrors Kotlin Int; decode_with range-checks the result.
    p.wrapping_sub(1)
}

fn encode_with(bytes: &[u8], map: fn(u32) -> u32) -> String {
    let mut out = String::new();
    let mut data = 0u32;
    let mut bits = 0u32;
    for &b in bytes {
        data |= (b as u32) << bits;
        bits += 8;
        if bits > 19 {
            push_codepoint(&mut out, map((data & 0xFFFFF) + 34));
            data >>= 20;
            bits %= 20;
        }
    }
    if bits != 0 {
        push_codepoint(&mut out, map((data & 0xFFFFF) + 34));
    }
    out
}

fn push_codepoint(out: &mut String, point: u32) {
    // Both maps provably never emit surrogates or > 0x10FFFF over the whole
    // input domain (see alphabet_maps_total_injective test).
    out.push(char::from_u32(point).expect("wire alphabet emitted an invalid code point"));
}

fn decode_with(text: &str, unmap: fn(u32) -> u32) -> Result<Vec<u8>, CryptoError> {
    let count = text.chars().count();
    let mut result = vec![0u8; (count * 20 + 7) / 8];
    let mut bit = 0usize;
    for ch in text.chars() {
        let point = ch as u32;
        if point >= 0x10FFFF - 0x800 {
            return Err(invalid("Invalid C2C code point"));
        }
        // Fail-closed deviation: Kotlin lets unmapped-34 go negative and
        // corrupts bytes; we reject out-of-range groups outright.
        let value = unmap(point)
            .checked_sub(34)
            .filter(|&v| v <= 0xFFFFF)
            .ok_or_else(|| invalid("Invalid C2C code point"))?;
        let byte = bit / 8;
        if byte + 2 >= result.len() {
            return Err(invalid("Invalid C2C code point"));
        }
        let off = (bit % 8) as u32;
        result[byte] |= (value << off) as u8;
        result[byte + 1] |= (value >> (8 - off)) as u8;
        result[byte + 2] |= (value >> (16 - off)) as u8;
        bit += 20;
    }
    Ok(result)
}

pub fn encode_cc(bytes: &[u8]) -> String {
    encode_with(bytes, cc_map)
}

pub fn decode_cc(text: &str) -> Result<Vec<u8>, CryptoError> {
    decode_with(text, cc_unmap)
}

pub fn encode_spotlight(bytes: &[u8]) -> String {
    encode_with(bytes, spotlight_map)
}

pub fn decode_spotlight(text: &str) -> Result<Vec<u8>, CryptoError> {
    decode_with(text, spotlight_unmap)
}

// ---------------------------------------------------------------------------
// gzip (L288-304) without flate2: stored-block writer, full inflate reader
// ---------------------------------------------------------------------------

/// Valid gzip container with stored (BTYPE=00) deflate blocks. Java's
/// GZIPInputStream inflates stored blocks, so this is wire-compatible.
pub fn gzip(data: &[u8]) -> Vec<u8> {
    let mut out = vec![0x1f, 0x8b, 0x08, 0x00, 0, 0, 0, 0, 0x00, 0xff];
    if data.is_empty() {
        out.extend_from_slice(&[0x01, 0x00, 0x00, 0xff, 0xff]);
    } else {
        let mut chunks = data.chunks(65535).peekable();
        while let Some(chunk) = chunks.next() {
            let last = chunks.peek().is_none();
            out.push(if last { 0x01 } else { 0x00 });
            let len = chunk.len() as u16;
            out.extend_from_slice(&len.to_le_bytes());
            out.extend_from_slice(&(!len).to_le_bytes());
            out.extend_from_slice(chunk);
        }
    }
    out.extend_from_slice(&crc32(data).to_le_bytes());
    out.extend_from_slice(&(data.len() as u32).to_le_bytes());
    out
}

fn crc32(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in data {
        crc ^= b as u32;
        for _ in 0..8 {
            crc = (crc >> 1) ^ (0xEDB8_8320u32 & (crc & 1).wrapping_neg());
        }
    }
    !crc
}

/// ungzip with the 65536-byte decompressed cap, CRC32 + ISIZE verification.
pub fn ungzip(bytes: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if bytes.len() < 18 || bytes[0] != 0x1f || bytes[1] != 0x8b || bytes[2] != 8 {
        return Err(invalid("Not a gzip stream"));
    }
    let flg = bytes[3];
    if flg & 0xE0 != 0 {
        return Err(invalid("Invalid gzip flags"));
    }
    let end = bytes.len() - 8; // trailer reserved
    let mut pos = 10usize;
    if flg & 4 != 0 {
        // FEXTRA
        if pos + 2 > end {
            return Err(invalid("Invalid gzip header"));
        }
        let xlen = u16::from_le_bytes([bytes[pos], bytes[pos + 1]]) as usize;
        pos += 2;
        if pos + xlen > end {
            return Err(invalid("Invalid gzip header"));
        }
        pos += xlen;
    }
    for flag in [8u8, 16] {
        // FNAME / FCOMMENT: NUL-terminated
        if flg & flag != 0 {
            while pos < end && bytes[pos] != 0 {
                pos += 1;
            }
            if pos >= end {
                return Err(invalid("Invalid gzip header"));
            }
            pos += 1;
        }
    }
    if flg & 2 != 0 {
        // FHCRC: skip (payload CRC below is the integrity gate)
        if pos + 2 > end {
            return Err(invalid("Invalid gzip header"));
        }
        pos += 2;
    }
    let (out, used) = inflate(&bytes[pos..end], MAX_DECOMPRESSED)?;
    if pos + used != end {
        return Err(invalid("Trailing data after gzip member"));
    }
    let trailer = &bytes[end..];
    let crc = u32::from_le_bytes([trailer[0], trailer[1], trailer[2], trailer[3]]);
    let isize = u32::from_le_bytes([trailer[4], trailer[5], trailer[6], trailer[7]]);
    if crc32(&out) != crc || out.len() as u32 != isize {
        return Err(invalid("Gzip checksum mismatch"));
    }
    Ok(out)
}

struct BitReader<'a> {
    data: &'a [u8],
    pos: usize,
    bitbuf: u32,
    bitcnt: u32,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        BitReader { data, pos: 0, bitbuf: 0, bitcnt: 0 }
    }

    fn bits(&mut self, need: u32) -> Result<u32, CryptoError> {
        while self.bitcnt < need {
            let b = *self
                .data
                .get(self.pos)
                .ok_or_else(|| invalid("Truncated deflate stream"))?;
            self.pos += 1;
            self.bitbuf |= (b as u32) << self.bitcnt;
            self.bitcnt += 8;
        }
        let val = self.bitbuf & ((1u32 << need) - 1);
        self.bitbuf >>= need;
        self.bitcnt -= need;
        Ok(val)
    }

    fn align_byte(&mut self) {
        self.bitbuf = 0;
        self.bitcnt = 0;
    }
}

/// Canonical Huffman decoder (puff.c-style counts/symbols tables).
struct Huffman {
    counts: [u16; 16],
    symbols: Vec<u16>,
}

impl Huffman {
    /// `is_dist`: distance trees may be incomplete (the fixed table has 30 of
    /// 32 five-bit codes; zlib emits single-code distance trees). Literal and
    /// code-length trees must be complete except a single symbol (puff.c rule).
    fn new(lengths: &[u8], is_dist: bool) -> Result<Huffman, CryptoError> {
        let mut counts = [0u16; 16];
        for &l in lengths {
            if l > 15 {
                return Err(invalid("Invalid Huffman length"));
            }
            counts[l as usize] += 1;
        }
        counts[0] = 0;
        let mut left: i32 = 1;
        for len in 1..16 {
            left <<= 1;
            left -= counts[len] as i32;
            if left < 0 {
                return Err(invalid("Over-subscribed Huffman code"));
            }
        }
        let total: u16 = counts.iter().sum();
        if left > 0 && !is_dist && left > 1 {
            return Err(invalid("Incomplete Huffman code"));
        }
        let mut offs = [0u16; 16];
        for len in 1..15 {
            offs[len + 1] = offs[len] + counts[len];
        }
        let mut symbols = vec![0u16; total as usize];
        for (sym, &l) in lengths.iter().enumerate() {
            if l != 0 {
                symbols[offs[l as usize] as usize] = sym as u16;
                offs[l as usize] += 1;
            }
        }
        Ok(Huffman { counts, symbols })
    }

    fn decode(&self, br: &mut BitReader<'_>) -> Result<u16, CryptoError> {
        let mut code: i32 = 0;
        let mut first: i32 = 0;
        let mut index: i32 = 0;
        for len in 1..16 {
            code |= br.bits(1)? as i32;
            let count = self.counts[len] as i32;
            if code - count < first {
                return Ok(self.symbols[(index + (code - first)) as usize]);
            }
            index += count;
            first += count;
            first <<= 1;
            code <<= 1;
        }
        Err(invalid("Invalid Huffman code"))
    }
}

const LEN_BASE: [u16; 29] = [
    3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115,
    131, 163, 195, 227, 258,
];
const LEN_EXTRA: [u8; 29] = [
    0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
];
const DIST_BASE: [u16; 30] = [
    1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537,
    2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
];
const DIST_EXTRA: [u8; 30] = [
    0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12,
    13, 13,
];
const CL_ORDER: [usize; 19] = [16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15];

fn fixed_tables() -> (Huffman, Huffman) {
    let mut lit = [0u8; 288];
    for (i, l) in lit.iter_mut().enumerate() {
        *l = if i < 144 {
            8
        } else if i < 256 {
            9
        } else if i < 280 {
            7
        } else {
            8
        };
    }
    let dist = [5u8; 30];
    (
        Huffman::new(&lit, false).expect("fixed literal table is valid"),
        Huffman::new(&dist, true).expect("fixed distance table is valid"),
    )
}

fn inflate_block(
    br: &mut BitReader<'_>,
    lit: &Huffman,
    dist: &Huffman,
    out: &mut Vec<u8>,
    cap: usize,
) -> Result<(), CryptoError> {
    loop {
        let sym = lit.decode(br)?;
        if sym < 256 {
            if out.len() >= cap {
                return Err(invalid("Decompressed C2C packet too large"));
            }
            out.push(sym as u8);
        } else if sym == 256 {
            return Ok(());
        } else {
            let idx = sym as usize - 257;
            if idx >= 29 {
                return Err(invalid("Invalid length symbol"));
            }
            let len = LEN_BASE[idx] as usize + br.bits(LEN_EXTRA[idx] as u32)? as usize;
            let dsym = dist.decode(br)? as usize;
            if dsym >= 30 {
                return Err(invalid("Invalid distance symbol"));
            }
            let distance = DIST_BASE[dsym] as usize + br.bits(DIST_EXTRA[dsym] as u32)? as usize;
            if distance > out.len() {
                return Err(invalid("Distance too far back"));
            }
            if out.len() + len > cap {
                return Err(invalid("Decompressed C2C packet too large"));
            }
            for _ in 0..len {
                let b = out[out.len() - distance];
                out.push(b);
            }
        }
    }
}

/// RFC1951 inflate. Returns (output, bytes consumed). `cap` bounds the output.
fn inflate(data: &[u8], cap: usize) -> Result<(Vec<u8>, usize), CryptoError> {
    let mut br = BitReader::new(data);
    let mut out = Vec::new();
    loop {
        let final_block = br.bits(1)?;
        let typ = br.bits(2)?;
        match typ {
            0 => {
                br.align_byte();
                let len = br.bits(16)? as usize;
                let nlen = br.bits(16)? as usize;
                if len != (!nlen & 0xFFFF) {
                    return Err(invalid("Invalid stored block length"));
                }
                if out.len() + len > cap {
                    return Err(invalid("Decompressed C2C packet too large"));
                }
                for _ in 0..len {
                    out.push(br.bits(8)? as u8);
                }
            }
            1 => {
                let (lit, dist) = fixed_tables();
                inflate_block(&mut br, &lit, &dist, &mut out, cap)?;
            }
            2 => {
                let hlit = br.bits(5)? as usize + 257;
                let hdist = br.bits(5)? as usize + 1;
                let hclen = br.bits(4)? as usize + 4;
                if hlit > 286 || hdist > 30 {
                    return Err(invalid("Too many Huffman symbols"));
                }
                let mut cl = [0u8; 19];
                for &idx in CL_ORDER.iter().take(hclen) {
                    cl[idx] = br.bits(3)? as u8;
                }
                let clh = Huffman::new(&cl, false)?;
                let mut lengths = vec![0u8; hlit + hdist];
                let mut i = 0usize;
                while i < lengths.len() {
                    let sym = clh.decode(&mut br)?;
                    match sym {
                        0..=15 => {
                            lengths[i] = sym as u8;
                            i += 1;
                        }
                        16 => {
                            if i == 0 {
                                return Err(invalid("Repeat with no previous length"));
                            }
                            let prev = lengths[i - 1];
                            let rep = 3 + br.bits(2)? as usize;
                            if i + rep > lengths.len() {
                                return Err(invalid("Length repeat overflow"));
                            }
                            for _ in 0..rep {
                                lengths[i] = prev;
                                i += 1;
                            }
                        }
                        17 => {
                            let rep = 3 + br.bits(3)? as usize;
                            if i + rep > lengths.len() {
                                return Err(invalid("Length repeat overflow"));
                            }
                            i += rep;
                        }
                        18 => {
                            let rep = 11 + br.bits(7)? as usize;
                            if i + rep > lengths.len() {
                                return Err(invalid("Length repeat overflow"));
                            }
                            i += rep;
                        }
                        _ => return Err(invalid("Invalid code length symbol")),
                    }
                }
                if lengths[256] == 0 {
                    return Err(invalid("Missing end-of-block code"));
                }
                let lit = Huffman::new(&lengths[..hlit], false)?;
                let dist = Huffman::new(&lengths[hlit..], true)?;
                inflate_block(&mut br, &lit, &dist, &mut out, cap)?;
            }
            _ => return Err(invalid("Invalid deflate block type")),
        }
        if final_block == 1 {
            break;
        }
    }
    Ok((out, br.pos))
}

// ---------------------------------------------------------------------------
// CC mode (L136-157)
// ---------------------------------------------------------------------------

pub fn cc_encrypt(payload: &[u8], key: &RsaPublicKey) -> Result<Vec<u8>, CryptoError> {
    let compressed = gzip(payload);
    let mut out = Vec::new();
    for chunk in compressed.chunks(CC_CHUNK) {
        out.extend(key.encrypt(&mut OsRng, Pkcs1v15Encrypt, chunk)?);
    }
    Ok(out)
}

pub fn cc_decrypt(bytes: &[u8], key: &RsaPrivateKey) -> Result<Vec<u8>, CryptoError> {
    let block = key.size();
    // Kotlin truncates to a multiple of 256; we reject trailing partial blocks
    // (fail-closed; honest senders always emit whole blocks).
    if bytes.is_empty() || block == 0 || bytes.len() % block != 0 {
        return Err(invalid("Invalid encrypted payload size"));
    }
    let mut decrypted = Vec::new();
    for chunk in bytes.chunks(block) {
        decrypted.extend(key.decrypt(Pkcs1v15Encrypt, chunk)?);
    }
    ungzip(&decrypted)
}

// ---------------------------------------------------------------------------
// Spotlight mode (L161-216)
// ---------------------------------------------------------------------------

fn spotlight_aad(sender: u128, recipient: u128) -> [u8; 33] {
    let mut aad = [0u8; 33];
    aad[0] = 1;
    aad[1..17].copy_from_slice(&sender.to_be_bytes());
    aad[17..33].copy_from_slice(&recipient.to_be_bytes());
    aad
}

pub fn spotlight_encrypt(
    payload: &[u8],
    key: &RsaPublicKey,
    sender: u128,
    recipient: u128,
) -> Result<Vec<u8>, CryptoError> {
    let compressed = gzip(payload);
    let aes_key = Aes256Gcm::generate_key(&mut OsRng);
    let iv = Aes256Gcm::generate_nonce(&mut OsRng);
    let cipher = Aes256Gcm::new(&aes_key);
    let aad = spotlight_aad(sender, recipient);
    let ciphertext = cipher.encrypt(&iv, Payload { msg: &compressed, aad: &aad })?;
    let wrapped = key.encrypt(&mut OsRng, Oaep::new::<Sha256>(), aes_key.as_slice())?;
    if wrapped.is_empty() || wrapped.len() > MAX_WRAPPED_KEY {
        return Err(invalid("Unsupported RSA key size"));
    }
    let mut body = Vec::with_capacity(3 + wrapped.len() + 12 + ciphertext.len());
    body.push(1);
    body.extend_from_slice(&(wrapped.len() as u16).to_be_bytes());
    body.extend_from_slice(&wrapped);
    body.extend_from_slice(&iv);
    body.extend_from_slice(&ciphertext);
    let mut out = Vec::with_capacity(3 + body.len());
    out.push((body.len() >> 16) as u8);
    out.push((body.len() >> 8) as u8);
    out.push(body.len() as u8);
    out.extend_from_slice(&body);
    Ok(out)
}

pub fn spotlight_decrypt(
    bytes: &[u8],
    key: &RsaPrivateKey,
    sender: u128,
    recipient: u128,
) -> Result<Vec<u8>, CryptoError> {
    if bytes.len() < 6 {
        return Err(invalid("Truncated Spotlight packet"));
    }
    let body_length =
        ((bytes[0] as usize) << 16) | ((bytes[1] as usize) << 8) | bytes[2] as usize;
    if body_length < 32 || bytes.len() < 3 + body_length {
        return Err(invalid("Invalid Spotlight packet length"));
    }
    let body = &bytes[3..3 + body_length];
    if body[0] != 1 {
        return Err(invalid("Unsupported Spotlight packet version"));
    }
    let key_length = ((body[1] as usize) << 8) | body[2] as usize;
    if key_length < 1 || key_length > MAX_WRAPPED_KEY || body.len() < 3 + key_length + 12 + 16 {
        return Err(invalid("Invalid Spotlight key length"));
    }
    let wrapped = &body[3..3 + key_length];
    let iv = &body[3 + key_length..3 + key_length + 12];
    let ciphertext = &body[3 + key_length + 12..];
    let aes_key = key.decrypt(Oaep::new::<Sha256>(), wrapped)?;
    if aes_key.len() != 32 {
        return Err(invalid("Invalid Spotlight session key"));
    }
    let cipher =
        Aes256Gcm::new_from_slice(&aes_key).map_err(|_| invalid("Invalid Spotlight session key"))?;
    let aad = spotlight_aad(sender, recipient);
    let compressed = cipher.decrypt(
        Nonce::<U12>::from_slice(iv),
        Payload { msg: ciphertext, aad: &aad },
    )?;
    ungzip(&compressed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::OnceLock;

    fn hex(s: &str) -> Vec<u8> {
        (0..s.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
            .collect()
    }

    fn cps(s: &str) -> String {
        s.split(',')
            .filter(|p| !p.is_empty())
            .map(|p| char::from_u32(p.parse().unwrap()).unwrap())
            .collect()
    }

    // Kotlin decodeWith allocates (codepoints*20+7)/8 bytes: the 20-bit
    // boundary leaves zero padding beyond the original data.
    fn padded(bytes: &[u8], codepoints: usize) -> Vec<u8> {
        let mut out = bytes.to_vec();
        out.resize((codepoints * 20 + 7) / 8, 0);
        out
    }

    static KEY: OnceLock<RsaPrivateKey> = OnceLock::new();
    fn key() -> &'static RsaPrivateKey {
        KEY.get_or_init(|| RsaPrivateKey::new(&mut OsRng, 2048).unwrap())
    }

    // Parity vectors: bytes (hex) + expected code points (decimal CSV) produced
    // by an exact replication of Kotlin encodeWith/mapCodepoint/spotlightMap.
    const VECTORS: &[(&str, &str, &str)] = &[
        ("", "", ""),
        ("00", "34", "35"),
        ("ffffff", "1050657,49", "1050660,50"),
        (
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f606162636465666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9fa0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebfc0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedfe0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f7f8f9fafbfcfdfeff",
            "133410,16466,462375,37026,791340,59634,71729,80195,400694,100755,729659,121315,8000,141876,339013,162436,667978,182996,996943,203556,277332,224117,606297,244677,935262,265237,215651,285798,544616,306358,873581,326918,153970,347479,482935,368039,811900,388599,92289,409160,421254,429720,750219,450280,28560,470841,359573,491401,688538,511961,1017503,532521,297892,553082,626857,573642,955822,594202,236211,614763,565176,635323,894141,655883,174530,676444,503495,697004,832460,717564,112849,738125,441814,758685,770779,779245,49120,799806,380133,820366,709098,840926,1038063,861486,318452,882047,647417,902607,976382,923167,256771,943728,585736,964288,914701,984848,195090,1005409,524055,1025969,853020,1046529,289",
            "133413,16469,462378,37029,791343,59637,71732,80198,400697,100758,729662,121318,8003,141879,339016,162439,667981,182999,996946,203559,277335,224120,606300,244680,935265,265240,215654,285801,544619,306361,873584,326921,153973,347482,482938,368042,811903,388602,92292,409163,421257,429723,750222,450283,28563,470844,359576,491404,688541,511964,1017506,532524,297895,553085,626860,573645,955825,594205,236214,614766,565179,635326,894144,655886,174533,676447,503498,697007,832463,717567,112852,738128,441817,758688,770782,779248,49123,799809,380136,820369,709101,840929,1038066,861489,318455,882050,647420,902610,976385,923170,256774,943731,585739,964291,914704,984851,195093,1005412,524058,1025972,853023,1046532,292",
        ),
        ("5d0000", "33,34", "129,35"),
        ("850000", "32,34", "170,35"),
        ("ded700", "57344,34", "57347,35"),
        ("ffff0f", "1050657,34", "1050660,35"),
        ("5b0000", "125,34", "126,35"),
        ("5c0000", "126,34", "128,35"),
        ("830000", "165,34", "168,35"),
        ("840000", "166,34", "169,35"),
        ("dcd700", "55294,34", "57345,35"),
        ("ddd700", "55295,34", "57346,35"),
        (
            "8989a57520456d8461815412eed4b530450bb7e399d48eb06e2f77e9f79571ba2fe5bcf3b9121393788ea918ee75e489567adb3f809291776f62ef99b3",
            "364971,135036,292199,532026,924278,746864,740690,934802,974011,455466,622417,616352,1032851,775796,180757,604499,628378,977324,650391,503178,16381,598346,161689,632600,213",
            "364974,135039,292202,532029,924281,746867,740693,934805,974014,455469,622420,616355,1032854,775799,180760,604502,628381,977327,650394,503181,16384,598349,161692,632603,216",
        ),
    ];

    #[test]
    fn alphabet_parity_with_kotlin_vectors() {
        for &(bytes_hex, cc, spt) in VECTORS {
            let bytes = hex(bytes_hex);
            assert_eq!(encode_cc(&bytes), cps(cc), "cc encode {bytes_hex}");
            assert_eq!(encode_spotlight(&bytes), cps(spt), "spt encode {bytes_hex}");
            let cc_text = cps(cc);
            let spt_text = cps(spt);
            assert_eq!(
                decode_cc(&cc_text).unwrap(),
                padded(&bytes, cc_text.chars().count()),
                "cc decode {bytes_hex}"
            );
            assert_eq!(
                decode_spotlight(&spt_text).unwrap(),
                padded(&bytes, spt_text.chars().count()),
                "spt decode {bytes_hex}"
            );
        }
    }

    #[test]
    fn alphabet_maps_total_injective() {
        let mut seen_cc = vec![false; 0x110000];
        let mut seen_spt = vec![false; 0x110000];
        for x in 34u32..=0x100021 {
            for (map, unmap, seen) in [
                (cc_map as fn(u32) -> u32, cc_unmap as fn(u32) -> u32, &mut seen_cc),
                (spotlight_map, spotlight_unmap, &mut seen_spt),
            ] {
                let p = map(x);
                assert!(p <= 0x10FFFF, "code point out of range");
                assert!(!(0xD800..=0xDFFF).contains(&p), "surrogate emitted");
                assert!(p != 127 && p != 167, "DEL or section sign emitted");
                assert!(!seen[p as usize], "map not injective at {x}");
                seen[p as usize] = true;
                assert_eq!(unmap(p), x, "unmap mismatch at {x}");
            }
        }
    }

    #[test]
    fn decode_rejects_bad_codepoints() {
        assert!(decode_cc("\u{10F7FF}").is_err()); // boundary: must be < 0x10FFFF-0x800
        assert!(decode_cc("\u{1}").is_err()); // unmapped - 34 negative
        assert!(decode_spotlight("\u{1}").is_err());
        // 127/167 are never EMITTED, but Kotlin's unmap treats them as
        // identity/section-sign and decodes; the RSA gate rejects the garbage.
        assert!(decode_spotlight("\u{7F}").is_ok());
        assert!(decode_cc("\u{A7}").is_ok());
    }

    #[test]
    fn header_exact_bytes() {
        assert_eq!(CC_HEADER.as_bytes(), [0x43, 0x43, 0xCE, 0x95, 0x4E, 0x43, 0x3A]);
        assert_eq!(SPOTLIGHT_HEADER.as_bytes(), b"SPTENC:");
        assert!(starts_with_packet(&format!("{CC_HEADER}x")));
        assert!(starts_with_packet(&format!("{SPOTLIGHT_HEADER}x")));
        assert!(!starts_with_packet("CCENC:x")); // Latin E must NOT match
        assert!(!starts_with_packet("plain"));
    }

    #[test]
    fn varint_known_answers() {
        for (value, expected) in [
            (0u32, vec![0u8]),
            (127, vec![0x7F]),
            (128, vec![0x80, 0x01]),
            (300, vec![0xAC, 0x02]),
            (32767, vec![0xFF, 0xFF, 0x01]),
        ] {
            let mut out = Vec::new();
            write_varint(&mut out, value);
            assert_eq!(out, expected);
            let mut pos = 0;
            assert_eq!(read_varint(&out, &mut pos).unwrap(), value);
            assert_eq!(pos, out.len());
        }
    }

    #[test]
    fn message_pack_roundtrip_and_strictness() {
        assert_eq!(pack_message("hi").unwrap(), vec![0, 2, b'h', b'i']);
        let long = "x".repeat(32767);
        for text in ["", "hi", "héllo wörld", "日本語テキスト", long.as_str()] {
            assert_eq!(unpack_message(&pack_message(text).unwrap()).unwrap(), text);
        }
        assert!(pack_message(&"x".repeat(32768)).is_err());
        assert!(unpack_message(&[]).is_err());
        assert!(unpack_message(&[1, 0]).is_err()); // packet id != 0
        assert!(unpack_message(&[0, 5, b'h', b'i']).is_err()); // length mismatch
        assert!(unpack_message(&[0, 0x80, 0x80, 2]).is_err()); // len 32768
        assert!(unpack_message(&[0, 0x80]).is_err()); // truncated varint
        assert!(unpack_message(&[0, 0x80, 0x80, 0x80, 0x80, 0x80, 0]).is_err()); // 6 bytes
        assert!(unpack_message(&[0, 1, 0xFF]).is_err()); // invalid UTF-8
    }

    // gzip vectors produced by Python zlib/gzip (Java-compatible deflate).
    const GZ_DYNAMIC: &str = "1f8b08000000000002ff0b2ec82fc9c94ccf285148cd4b2eaa2c28494d5148ce482c512848acccc94f4c5154081e5531aa62c0550000116cefdea8020000";
    const GZ_FIXED: &str = "1f8b08000000000000ffcb48cdc9c957c84022cbf38b72520026e65a8117000000";
    const GZ_STORED: &str = "1f8b08000000000004ff011400ebff73746f72656420626c6f636b207061796c6f6164bb40115b14000000";
    const GZ_EMPTY: &str = "1f8b08000000000002ff03000000000000000000";
    const GZ_HUFFMAN: &str = "1f8b08000000000002ffedcccb1580200c44d156a6026b714103a841a24204053fd59b363c87f5bcb9c61352e171c590e58a70726329613f2095324e9d37fb3e9864eed05bedc28341a38b4f0fc795747a2962e35424eb773e3a98a636b5a93f523fdc30bc0f08040000";
    const GZ_FLUSH: &str = "1f8b08000000000000ff4acc29c84854484a2d4954484fcccd4d54481c1518ee0200000000ffff4b2d4954484fcccd4d5448cc29c84854484a1d15188902001648d49dfc030000";
    const GZ_OVER: &str = "1f8b08000000000002ffedc13101000000c2a0aceb5fc2129e4001000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000006f0304e2291270110100";
    const GZ_AT: &str = "1f8b08000000000002ffedc181000000008020d7fd2116a90a0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000006a017cddc800000100";
    const GZ_MULTI_AT: &str = "1f8b08000000000002ffedc181000000008020d9fd1916a90a0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000006afda726df00000100";
    const GZ_MULTI_OVER: &str = "1f8b08000000000002ffedc13101000000c2a0b4eb5fc11a1e4001000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000af062df62f18a0860100";

    #[test]
    fn gzip_parses_java_vectors() {
        assert_eq!(ungzip(&hex(GZ_DYNAMIC)).unwrap(), b"Spotlight encrypted chat payload! ".repeat(20));
        assert_eq!(ungzip(&hex(GZ_FIXED)).unwrap(), b"hello hello hello world".to_vec());
        assert_eq!(ungzip(&hex(GZ_STORED)).unwrap(), b"stored block payload".to_vec());
        assert_eq!(ungzip(&hex(GZ_EMPTY)).unwrap(), Vec::<u8>::new());
        assert_eq!(
            ungzip(&hex(GZ_HUFFMAN)).unwrap(),
            b"The quick brown fox jumps over the lazy dog. Pack my box with five dozen liquor jugs. ".repeat(12)
        );
        assert_eq!(ungzip(&hex(GZ_FLUSH)).unwrap(), b"alpha beta gamma ".repeat(60));
    }

    #[test]
    fn gzip_cap_and_integrity() {
        assert!(ungzip(&hex(GZ_OVER)).is_err()); // 70000 > 65536 cap
        assert!(ungzip(&hex(GZ_MULTI_OVER)).is_err()); // 100000 > cap
        assert_eq!(ungzip(&hex(GZ_AT)).unwrap(), vec![b'b'; 65536]);
        assert_eq!(ungzip(&hex(GZ_MULTI_AT)).unwrap(), vec![b'd'; 65536]);
        let mut t = hex(GZ_STORED);
        let n = t.len();
        t[n - 8] ^= 1; // CRC32
        assert!(ungzip(&t).is_err());
        let mut t2 = hex(GZ_STORED);
        t2[15] ^= 1; // payload byte
        assert!(ungzip(&t2).is_err());
        assert!(ungzip(&hex(GZ_STORED)[..20]).is_err()); // truncated
        assert!(ungzip(b"not gzip at all........").is_err());
        let mut trailing = hex(GZ_EMPTY);
        trailing.push(0);
        assert!(ungzip(&trailing).is_err()); // single member only
    }

    #[test]
    fn gzip_roundtrip_stored_blocks() {
        for len in [0usize, 1, 100, 65535, 65536] {
            let data: Vec<u8> = (0..len).map(|i| (i % 251) as u8).collect();
            assert_eq!(ungzip(&gzip(&data)).unwrap(), data);
        }
        // Multi-block writer beyond the ungzip cap: check inflate directly.
        for len in [70000usize, 131071] {
            let data: Vec<u8> = (0..len).map(|i| (i % 251) as u8).collect();
            let gz = gzip(&data);
            let (out, used) = inflate(&gz[10..gz.len() - 8], 200000).unwrap();
            assert_eq!(out, data);
            assert_eq!(used, gz.len() - 18);
        }
    }

    #[test]
    fn gzip_header_flags() {
        // FNAME + empty final stored block
        let mut v = vec![0x1f, 0x8b, 0x08, 0x08, 0, 0, 0, 0, 0x00, 0xff];
        v.extend_from_slice(b"name\0");
        v.extend_from_slice(&[0x01, 0x00, 0x00, 0xff, 0xff]);
        v.extend_from_slice(&0u32.to_le_bytes());
        v.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(ungzip(&v).unwrap(), Vec::<u8>::new());
        // FEXTRA
        let mut e = vec![0x1f, 0x8b, 0x08, 0x04, 0, 0, 0, 0, 0x00, 0xff];
        e.extend_from_slice(&3u16.to_le_bytes());
        e.extend_from_slice(b"abc");
        e.extend_from_slice(&[0x01, 0x00, 0x00, 0xff, 0xff]);
        e.extend_from_slice(&0u32.to_le_bytes());
        e.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(ungzip(&e).unwrap(), Vec::<u8>::new());
        // Reserved flag bits rejected.
        let mut r = v.clone();
        r[3] |= 0x20;
        assert!(ungzip(&r).is_err());
        // Corrupted FNAME region no longer inflates.
        let mut u = v.clone();
        u[14] = b'x';
        assert!(ungzip(&u).is_err());
    }

    #[test]
    fn crc32_known_answer() {
        assert_eq!(crc32(b"123456789"), 0xCBF4_3926);
        assert_eq!(crc32(b""), 0);
    }

    #[test]
    fn cc_roundtrip_and_tamper() {
        let priv_key = key();
        let pub_key = RsaPublicKey::from(priv_key);
        let long = "long message ".repeat(60);
        for text in ["", "hi", "h\u{e9}llo w\u{f6}rld", long.as_str()] {
            let payload = pack_message(text).unwrap();
            let ct = cc_encrypt(&payload, &pub_key).unwrap();
            assert_eq!(ct.len() % 256, 0);
            assert_eq!(unpack_message(&cc_decrypt(&ct, priv_key).unwrap()).unwrap(), text);
        }
        let ct = cc_encrypt(&pack_message("tamper target").unwrap(), &pub_key).unwrap();
        let mut flipped = ct.clone();
        flipped[10] ^= 0xFF;
        assert!(cc_decrypt(&flipped, priv_key).is_err());
        assert!(cc_decrypt(&ct[..ct.len() - 1], priv_key).is_err()); // truncation
        assert!(cc_decrypt(&[], priv_key).is_err());
        let mut appended = ct.clone();
        appended.push(0);
        assert!(cc_decrypt(&appended, priv_key).is_err());
        // Reorder / block drop need >= 2 blocks.
        let ct2 = cc_encrypt(&pack_message(&"x".repeat(600)).unwrap(), &pub_key).unwrap();
        assert!(ct2.len() >= 512);
        let mut swapped = ct2.clone();
        swapped[..256].copy_from_slice(&ct2[256..512]);
        swapped[256..512].copy_from_slice(&ct2[..256]);
        assert!(cc_decrypt(&swapped, priv_key).is_err());
        assert!(cc_decrypt(&ct2[..ct2.len() - 256], priv_key).is_err()); // dropped block
        let other = RsaPrivateKey::new(&mut OsRng, 2048).unwrap();
        assert!(cc_decrypt(&ct, &other).is_err());
    }

    #[test]
    fn spotlight_roundtrip_and_tamper() {
        let priv_key = key();
        let pub_key = RsaPublicKey::from(priv_key);
        let s = 0x0123456789abcdef0123456789abcdefu128;
        let r = 0xfedcba9876543210fedcba9876543210u128;
        let long = "y".repeat(1000);
        for text in ["", "secret", long.as_str()] {
            let payload = pack_message(text).unwrap();
            let pkt = spotlight_encrypt(&payload, &pub_key, s, r).unwrap();
            let bl = ((pkt[0] as usize) << 16) | ((pkt[1] as usize) << 8) | pkt[2] as usize;
            assert_eq!(pkt.len(), 3 + bl);
            assert_eq!(pkt[3], 1);
            let kl = ((pkt[4] as usize) << 8) | pkt[5] as usize;
            assert_eq!(kl, 256);
            assert_eq!(unpack_message(&spotlight_decrypt(&pkt, priv_key, s, r).unwrap()).unwrap(), text);
        }
        let pkt = spotlight_encrypt(&pack_message("auth").unwrap(), &pub_key, s, r).unwrap();
        let pkt2 = spotlight_encrypt(&pack_message("auth").unwrap(), &pub_key, s, r).unwrap();
        assert_ne!(pkt, pkt2); // fresh session key + IV per message
        assert!(spotlight_decrypt(&pkt, priv_key, r, s).is_err()); // swapped AAD
        assert!(spotlight_decrypt(&pkt, priv_key, s, r ^ 1).is_err()); // wrong recipient
        assert!(spotlight_decrypt(&pkt, priv_key, s ^ 1, r).is_err()); // wrong sender
        let mut t = pkt.clone();
        let n = t.len();
        t[n - 1] ^= 1; // GCM tag
        assert!(spotlight_decrypt(&t, priv_key, s, r).is_err());
        let mut t2 = pkt.clone();
        t2[10] ^= 1; // wrapped key
        assert!(spotlight_decrypt(&t2, priv_key, s, r).is_err());
        assert!(spotlight_decrypt(&pkt[..pkt.len() - 1], priv_key, s, r).is_err());
        assert!(spotlight_decrypt(&pkt[..5], priv_key, s, r).is_err());
        let mut t3 = pkt.clone();
        t3[3] = 2; // version
        assert!(spotlight_decrypt(&t3, priv_key, s, r).is_err());
        let mut t4 = pkt.clone();
        t4[0] = 0xFF; // body length
        assert!(spotlight_decrypt(&t4, priv_key, s, r).is_err());
        let other = RsaPrivateKey::new(&mut OsRng, 2048).unwrap();
        assert!(spotlight_decrypt(&pkt, &other, s, r).is_err());
    }
}
