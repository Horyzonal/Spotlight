//! Bounded arithmetic used by the palette. Standalone: `rustc --test src/calculator.rs`.

#[derive(Debug, PartialEq)]
pub struct Calculation {
    pub value: f64,
    pub display: String,
    pub stacks: String,
}

pub fn evaluate(input: &str) -> Option<Calculation> {
    if input.encode_utf16().count() > 512 {
        return None;
    }
    let mut parser = Parser { text: input, position: 0, depth: 0 };
    let value = parser.expression()?;
    parser.space();
    if parser.position != input.len() {
        return None;
    }
    let value = if value == 0.0 { 0.0 } else { value };
    let quotient = (value / 64.0) as i64;
    let surplus = value - quotient as f64 * 64.0;
    Some(Calculation {
        value,
        display: format(value),
        stacks: format!("{quotient} stacks + {}", format(surplus)),
    })
}

fn format(value: f64) -> String {
    if value == 0.0 { "0".into() } else { value.to_string() }
}

fn bounded(value: f64) -> Option<f64> {
    (value.is_finite() && value.abs() <= 1e15).then_some(value)
}

struct Parser<'a> {
    text: &'a str,
    position: usize,
    depth: usize,
}

impl Parser<'_> {
    fn space(&mut self) {
        while let Some(c) = self.text[self.position..].chars().next() {
            // Kotlin Char.isWhitespace uses Java whitespace or Unicode space characters.
            if !((c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c)) { break; }
            self.position += c.len_utf8();
        }
    }

    fn take(&mut self, c: u8) -> bool {
        self.space();
        if self.text.as_bytes().get(self.position) == Some(&c) {
            self.position += 1;
            true
        } else {
            false
        }
    }

    fn expression(&mut self) -> Option<f64> {
        let mut value = self.product()?;
        loop {
            if self.take(b'+') { value = bounded(value + self.product()?)?; }
            else if self.take(b'-') { value = bounded(value - self.product()?)?; }
            else { return Some(value); }
        }
    }

    fn product(&mut self) -> Option<f64> {
        let mut value = self.unary()?;
        loop {
            if self.take(b'*') { value = bounded(value * self.unary()?)?; }
            else if self.take(b'/') {
                let right = self.unary()?;
                if right == 0.0 { return None; }
                value = bounded(value / right)?;
            } else if self.take(b'%') {
                let right = self.unary()?;
                if right == 0.0 { return None; }
                value = bounded(value % right)?;
            } else { return Some(value); }
        }
    }

    fn unary(&mut self) -> Option<f64> {
        self.depth += 1;
        if self.depth > 64 { return None; }
        let result = if self.take(b'+') { self.unary() }
        else if self.take(b'-') { self.unary().map(|v| -v) }
        else {
            self.atom().and_then(|value| {
                if self.take(b'^') { bounded(value.powf(self.unary()?)) } else { Some(value) }
            })
        };
        self.depth -= 1;
        result
    }

    fn atom(&mut self) -> Option<f64> {
        if self.take(b'(') {
            let value = self.expression()?;
            return self.take(b')').then_some(value);
        }
        self.space();
        let start = self.position;
        let bytes = self.text.as_bytes();
        while matches!(bytes.get(self.position), Some(b'0'..=b'9' | b'.')) { self.position += 1; }
        if matches!(bytes.get(self.position), Some(b'e' | b'E')) {
            self.position += 1;
            if matches!(bytes.get(self.position), Some(b'+' | b'-')) { self.position += 1; }
            while matches!(bytes.get(self.position), Some(b'0'..=b'9')) { self.position += 1; }
        }
        if self.position == start { return None; }
        bounded(self.text[start..self.position].parse().ok()?)
    }
}

/// Offline Java utility calculators. `map`/`brew` return native requests in the palette.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UtilityRequest { pub id: String, pub text: String }

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Answer {
    pub title: String,
    pub detail: String,
    pub copy: Option<String>,
    pub example: Option<String>,
    pub native: Option<UtilityRequest>,
}

pub struct Tool {
    pub id: &'static str, pub title: &'static str, pub syntax: &'static str,
    pub example: &'static str, pub palette_example: &'static str,
}

pub const TOOLS: &[Tool] = &[
    Tool { id: "coords", title: "Block / chunk / region", syntax: "block|chunk|region x z (signed integers; floor division)", example: "block -1 -513", palette_example: "coords block -1 -513" },
    Tool { id: "time", title: "Ticks / redstone ticks / time", syntax: "value tick|rt|s|m|h|day (day = 24000 ticks; nominal 20 TPS)", example: "100 rt", palette_example: "100 redstone ticks to seconds" },
    Tool { id: "portal", title: "Portal coordinates / linking conflicts", syntax: "overworld|nether x y z; [name dimension x y z; ...] (supplied portal blocks only)", example: "overworld 800 64 -800; A nether 100 64 -100; B nether 108 70 -100", palette_example: "portal 800 64 -800" },
    Tool { id: "map", title: "Nearest map-color blocks", syntax: "#RRGGBB [1..64 results] [base|low|normal|high|lowest]", example: "#80A060 10 base", palette_example: "map #80A060 10 base" },
    Tool { id: "beacon", title: "Beacon pyramid resources", syntax: "levels(1..4) [independent beacons(1..1000000)]", example: "4 1", palette_example: "4 level beacon" },
    Tool { id: "xp", title: "XP points / levels", syntax: "level 0..1000000 | points total | between fromLevel toLevel", example: "points 1395", palette_example: "xp level 30" },
    Tool { id: "repair", title: "Anvil repair cost estimate", syntax: "prior leftPenalty rightPenalty suppliedWorkLevels | material damage maxDurability materials leftPenalty rightPenalty", example: "material 900 1561 4 3 1", palette_example: "repair material 900 1561 4 3 1" },
    Tool { id: "brew", title: "Potion brewing paths", syntax: "[potion|splash_potion|lingering_potion@]targetPotion (from drinkable water; native local recipes)", example: "splash_potion@long_swiftness", palette_example: "brew splash_potion@long_swiftness" },
    Tool { id: "redstone", title: "Signal / comparator / repeater", syntax: "wire strength dustSteps | compare|subtract rear side | container count/maxPerSlot,... (0/64 empty) | repeater delays(1..4),...", example: "container 64/64,32/64,0/64", palette_example: "redstone container 64/64,32/64,0/64" },
    Tool { id: "slime", title: "Slime chunk (supplied seed)", syntax: "signedLongSeed chunkX chunkZ (Java edition; no seed lookup)", example: "12345 -12 34", palette_example: "slime 12345 -12 34" },
    Tool { id: "armor", title: "Armor / toughness / EPF damage", syntax: "damage armor(0..30) toughness(0..20) effectiveEPF(0..20) physical|bypass|bypass_all", example: "20 20 8 4 physical", palette_example: "armor 20 20 8 4 physical" },
];

type UtilityResult<T> = Result<T, String>;
pub const MAX_LEVEL: i32 = 1_000_000;

fn kotlin_space(c: char) -> bool {
    (c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c)
}
fn regex_space(c: char) -> bool { matches!(c, ' ' | '\t' | '\n' | '\r' | '\u{b}' | '\u{c}') }
fn tokens(text: &str) -> Vec<&str> { text.trim_matches(kotlin_space).split(regex_space).filter(|s| !s.is_empty()).collect() }
fn require(ok: bool, message: &str) -> UtilityResult<()> { if ok { Ok(()) } else { Err(message.into()) } }
fn arity(a: &[&str], size: usize) -> UtilityResult<()> {
    require(a.len() == size, &format!("Expected {size} arguments; received {}", a.len()))
}
// Kotlin integer parsers use Character.digit on UTF-16 chars, including BMP decimal digits.
fn java_long(s: &str) -> Option<i64> {
    const ZEROES: &[u32] = &[0x30, 0x660, 0x6f0, 0x7c0, 0x966, 0x9e6, 0xa66, 0xae6, 0xb66, 0xbe6, 0xc66, 0xce6, 0xd66, 0xde6, 0xe50, 0xed0, 0xf20, 0x1040, 0x1090, 0x17e0, 0x1810, 0x1946, 0x19d0, 0x1a80, 0x1a90, 0x1b50, 0x1bb0, 0x1c40, 0x1c50, 0xa620, 0xa8d0, 0xa900, 0xa9d0, 0xa9f0, 0xaa50, 0xabf0, 0xff10];
    let (negative, body) = if let Some(s) = s.strip_prefix('-') { (true, s) } else { (false, s.strip_prefix('+').unwrap_or(s)) };
    if body.is_empty() { return None; }
    let mut value = 0_i64;
    for c in body.chars() {
        let digit = ZEROES.iter().find_map(|&zero| (zero..zero + 10).contains(&(c as u32)).then(|| (c as u32 - zero) as i64))?;
        value = value.checked_mul(10)?.checked_sub(digit)?;
    }
    if negative { Some(value) } else { value.checked_neg() }
}
fn integer(s: &str, min: i32, max: i32) -> UtilityResult<i32> {
    java_long(s).and_then(|n| i32::try_from(n).ok()).filter(|n| (min..=max).contains(n))
        .ok_or_else(|| format!("Expected integer {min}..{max}: {s}"))
}
fn int(s: &str) -> UtilityResult<i32> { integer(s, i32::MIN, i32::MAX) }

// Java uses a decimal point for integral doubles, scientific notation outside [1e-3,1e7).
fn java_double(n: f64) -> String {
    if n == 0.0 { return if n.is_sign_negative() { "-0.0" } else { "0.0" }.into(); }
    if n.abs() >= 1e7 || n.abs() < 0.001 {
        let s = format!("{n:e}");
        let (m, e) = s.split_once('e').unwrap();
        format!("{}{}E{}", m, if m.contains('.') { "" } else { ".0" }, e.parse::<i32>().unwrap())
    } else {
        let s = n.to_string();
        if s.contains('.') { s } else { format!("{s}.0") }
    }
}
fn finite(s: &str, min: f64, max: f64) -> UtilityResult<f64> {
    // Java floating-point suffixes are legal; non-finite values never are.
    let raw = s.trim_matches(|c: char| c <= ' ');
    let raw = raw.strip_suffix(['d', 'D', 'f', 'F']).unwrap_or(raw);
    let parsed = raw.parse::<f64>().ok().or_else(|| java_hex_double(raw));
    parsed.filter(|n| n.is_finite() && (min..=max).contains(n))
        .ok_or_else(|| format!("Expected finite number {}..{}: {s}", java_double(min), java_double(max)))
}

fn java_hex_double(raw: &str) -> Option<f64> {
    let (sign, raw) = if let Some(s) = raw.strip_prefix('-') { (-1., s) } else { (1., raw.strip_prefix('+').unwrap_or(raw)) };
    let raw = raw.strip_prefix("0x").or_else(|| raw.strip_prefix("0X"))?;
    let (mantissa, exponent) = raw.split_once(['p', 'P'])?;
    let exponent = exponent.parse::<i32>().ok()?;
    let mut value = 0.; let mut fraction = None; let mut digits = 0;
    for c in mantissa.chars() {
        if c == '.' { if fraction.is_some() { return None; } fraction = Some(0); continue; }
        let digit = c.to_digit(16)?; digits += 1;
        value = value * 16. + digit as f64;
        if let Some(n) = &mut fraction { *n += 1; }
    }
    if digits == 0 { return None; }
    Some(sign * value * 2_f64.powi(exponent.saturating_sub(fraction.unwrap_or(0) * 4)))
}

pub fn calculate(id: &str, text: &str) -> UtilityResult<String> {
    require(text.encode_utf16().count() <= 32768, "Input limit: 32768 characters")?;
    let a = tokens(text);
    match id {
        "coords" => { arity(&a, 3)?; coordinates(a[0], int(a[1])?, int(a[2])?) }
        "time" => { arity(&a, 2)?; time(a[0], a[1]) }
        "portal" => portal_text(text),
        "beacon" => {
            require((1..=2).contains(&a.len()), "levels [beacons]")?;
            beacon(integer(a[0], 1, 4)?, if a.len() == 2 { integer(a[1], 1, 1_000_000)? } else { 1 })
        }
        "xp" => match a.first().copied() {
            Some("level") => {
                arity(&a, 2)?; let l = integer(a[1], 0, MAX_LEVEL)?;
                Ok(format!("Level {l} starts at {} points; next level needs {} points. No partial bar assumed.", xp_at_level(l)?, xp_to_next(l)?))
            }
            Some("points") => {
                arity(&a, 2)?;
                let max = xp_at_level(MAX_LEVEL)?;
                let p = java_long(a[1]).filter(|n| (0..=max).contains(n)).ok_or_else(|| format!("Points must be 0..{max}"))?;
                let l = level_at_xp(p)?;
                Ok(format!("Level {l} + {}/{} points; total={p}", p - xp_at_level(l)?, xp_to_next(l)?))
            }
            Some("between") => {
                arity(&a, 3)?; let from = integer(a[1], 0, MAX_LEVEL)?; let to = integer(a[2], from, MAX_LEVEL)?;
                Ok(format!("{} points from level {from} to {to} (empty bars).", xp_at_level(to)? - xp_at_level(from)?))
            }
            _ => Err("Use level, points, or between".into()),
        }
        "repair" => repair_text(&a),
        "redstone" => redstone(&a),
        "slime" => {
            arity(&a, 3)?;
            let seed = java_long(a[0]).ok_or("Seed must be a signed 64-bit integer")?;
            let x = int(a[1])?; let z = int(a[2])?;
            Ok(format!("Chunk {x},{z}: slime={}. Java edition algorithm only; not a spawn guarantee (height, light, difficulty, mob cap still apply). Seed supplied by user.", slime(seed, x, z)))
        }
        "armor" => {
            arity(&a, 5)?;
            let damage = finite(a[0], 0., 1e9)?; let armor_value = finite(a[1], 0., 30.)?;
            let toughness = finite(a[2], 0., 20.)?; let epf = finite(a[3], 0., 20.)?;
            let result = armor(damage, armor_value, toughness, epf, a[4])?;
            Ok(format!("Remaining damage={} health points ({} hearts).\nPhysical: D*(1-clamp(A-D/(2+T/4),A/5,20)/25); then *(1-EPF/25). Bypass skips armor/toughness only; bypass_all also skips EPF.\nAssumes Java vanilla attributes, zero armor-effectiveness enchantment on attacker, no Resistance/absorption/shield/blocking/invulnerability/difficulty scaling. EPF must be effective for this damage type, capped at 20; raw enchantment level sum is NOT universally EPF. Damage tags/server rules may differ.", java_double(result), java_double(result / 2.)))
        }
        _ => Err(format!("Native calculator required: {id}")),
    }
}

pub fn coordinates(unit: &str, x: i32, z: i32) -> UtilityResult<String> {
    let scale = match unit { "block" => 1, "chunk" => 16, "region" => 512, _ => return Err("Use block, chunk, or region".into()) };
    let axis = |n: i32| -> UtilityResult<String> {
        let lo = n as i64 * scale; let hi = lo + scale - 1;
        require(lo >= i32::MIN as i64 && hi <= i32::MAX as i64, "Block coordinate range exceeds signed 32-bit bounds")?;
        Ok(format!("block={lo}..{hi}; chunk={}..{}; region={}..{}; local block={}; local chunk={}", lo.div_euclid(16), hi.div_euclid(16), lo.div_euclid(512), hi.div_euclid(512), lo.rem_euclid(16), lo.div_euclid(16).rem_euclid(32)))
    };
    Ok(format!("X: {}\nZ: {}\nRegion file: r.{}.{}.mca; ranges inclusive; local values at range start.", axis(x)?, axis(z)?, (x as i64 * scale).div_euclid(512), (z as i64 * scale).div_euclid(512)))
}

pub fn time(value: &str, unit: &str) -> UtilityResult<String> {
    let raw = value.strip_prefix('+').unwrap_or(value);
    let (whole, frac) = raw.split_once('.').map_or((raw, ""), |(w, f)| (w, f));
    require(value.len() <= 32 && (1..=16).contains(&whole.len()) && whole.bytes().all(|b| b.is_ascii_digit()) &&
        (!raw.contains('.') || (1..=9).contains(&frac.len())) && frac.bytes().all(|b| b.is_ascii_digit()),
        "Use nonnegative decimal, <=16 integer / 9 fractional digits, no exponent")?;
    const FACTORS: [(&str, i128); 6] = [("tick", 1), ("rt", 2), ("s", 20), ("m", 1200), ("h", 72000), ("day", 24000)];
    let factor = FACTORS.iter().find(|(u, _)| *u == unit).ok_or("Units: [tick, rt, s, m, h, day]")?.1;
    // Fixed nanounits retain every accepted input digit. i128 covers the bounded intermediates.
    let nanos = (whole.parse::<i128>().unwrap() * 1_000_000_000 + if frac.is_empty() { 0 } else { frac.parse::<i128>().unwrap() * 10_i128.pow(9 - frac.len() as u32) }) * factor;
    require(nanos <= 1_000_000_000_000_000_000_000_000, "Limit: 10^15 game ticks")?;
    let mut rows = Vec::new();
    for (name, divisor) in FACTORS {
        let scaled = (nanos * 1000 + divisor / 2) / divisor;
        let whole = scaled / 1_000_000_000_000;
        let frac = format!("{:012}", scaled % 1_000_000_000_000);
        let frac = frac.trim_end_matches('0');
        rows.push(format!("{name}={whole}{}{}", if frac.is_empty() { "" } else { "." }, frac));
    }
    Ok(rows.join("\n") + "\nNominal 20 TPS; rt=2 game ticks; day=20 real minutes. Fractions allowed; rounded to 12 decimal places, not measured server time.")
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Portal { pub name: String, pub dimension: String, pub x: i32, pub y: i32, pub z: i32 }
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PortalCandidate { pub portal: Portal, pub distance_squared: i64 }
fn validate_portal(p: &Portal) -> UtilityResult<()> {
    require(matches!(p.dimension.as_str(), "overworld" | "nether"), "Dimension: overworld or nether")?;
    require((-29_999_984..=29_999_984).contains(&p.x) && (-29_999_984..=29_999_984).contains(&p.z) && (-20_000_000..=20_000_000).contains(&p.y), "Portal X/Z within +/-29999984, Y within +/-20000000")
}
pub fn portal_candidates(source: &Portal, portals: &[Portal]) -> UtilityResult<Vec<PortalCandidate>> {
    validate_portal(source)?; require(portals.len() <= 256, "Portal limit: 256")?;
    for p in portals { validate_portal(p)?; }
    let nether = source.dimension == "overworld";
    let x = if nether { (source.x as i64).div_euclid(8) } else { source.x as i64 * 8 };
    let z = if nether { (source.z as i64).div_euclid(8) } else { source.z as i64 * 8 };
    let radius = if nether { 16 } else { 128 };
    let mut candidates: Vec<_> = portals.iter().filter(|p| p.dimension != source.dimension && (p.x as i64 - x).abs() <= radius && (p.z as i64 - z).abs() <= radius).map(|p| {
        let dx = p.x as i64 - x; let dy = p.y as i64 - source.y as i64; let dz = p.z as i64 - z;
        PortalCandidate { portal: p.clone(), distance_squared: dx * dx + dy * dy + dz * dz }
    }).collect();
    candidates.sort_by(|a, b| a.distance_squared.cmp(&b.distance_squared).then(a.portal.y.cmp(&b.portal.y)).then_with(|| a.portal.name.encode_utf16().cmp(b.portal.name.encode_utf16())));
    Ok(candidates)
}
fn portal_text(text: &str) -> UtilityResult<String> {
    let parts: Vec<_> = text.split(';').collect();
    require(parts.len() <= 257 && parts.iter().all(|p| !p.chars().all(kotlin_space)), "Use source; name dimension x y z; ... (<=256 portals, no empty rows)")?;
    let parse = |row: &str, source: bool| -> UtilityResult<Portal> {
        let a = tokens(row); arity(&a, if source { 4 } else { 5 })?;
        let o = usize::from(!source);
        let p = Portal { name: if source { "source" } else { a[0] }.into(), dimension: a[o].into(), x: int(a[o + 1])?, y: int(a[o + 2])?, z: int(a[o + 3])? };
        validate_portal(&p)?; Ok(p)
    };
    let source = parse(parts[0], true)?;
    let portals = parts[1..].iter().map(|s| parse(s, false)).collect::<UtilityResult<Vec<_>>>()?;
    let mut names = std::collections::HashSet::new();
    require(portals.iter().all(|p| names.insert(&p.name)), "Portal names must be unique")?;
    let nether = source.dimension == "overworld";
    let tx = if nether { source.x as f64 / 8. } else { source.x as f64 * 8. };
    let tz = if nether { source.z as f64 / 8. } else { source.z as f64 * 8. };
    let candidates = portal_candidates(&source, &portals)?;
    let result = if let Some(first) = candidates.first() {
        let tied: Vec<_> = candidates.iter().take_while(|c| c.distance_squared == first.distance_squared && c.portal.y == first.portal.y).map(|c| c.portal.name.as_str()).collect();
        format!("Estimated winner={}; {} competing supplied candidates.\n{}", if tied.len() > 1 { format!("UNRESOLVED TIE: {}", tied.join(", ")) } else { first.portal.name.clone() }, candidates.len() - 1, candidates.iter().map(|c| format!("{}: squared distance={}", c.portal.name, c.distance_squared)).collect::<Vec<_>>().join("\n"))
    } else { "No supplied candidate; vanilla may find an unlisted portal or create one.".into() };
    Ok(format!("Target {}: x={} y={} z={}; floored block={},{},{}\nSearch square radius={}; 3D distance, lower Y tie-break.\n{result}\nEstimate only: each entry represents one eligible portal interior/POI block, not frame center. Unknown blocks, border clamping, portal shape, entry offset, eligibility, server changes excluded. No chunks scanned/loaded; reverse linking requires a separate calculation.", if nether { "nether" } else { "overworld" }, java_double(tx), source.y, java_double(tz), tx.floor() as i64, source.y, tz.floor() as i64, if nether { 16 } else { 128 }))
}

pub fn beacon(levels: i32, count: i32) -> UtilityResult<String> {
    require((1..=4).contains(&levels) && (1..=1_000_000).contains(&count), "Failed requirement.")?;
    let layers: Vec<i64> = (1..=levels as i64).map(|n| (2 * n + 1).pow(2)).collect();
    let blocks = layers.iter().sum::<i64>() * count as i64;
    Ok(format!("Bottom to top per pyramid: {} blocks\n{count} independent level-{levels} pyramids: {blocks} mineral blocks ({} stacks + {}); {} ingots/gems if crafting all blocks.\nIron/gold/emerald/diamond/netherite blocks may mix; no shared layers assumed. Netherite uses 9 ingots/block, not raw debris.\nBeacon crafting: {} glass, {} obsidian, {count} nether stars. Activation payment extra: 1 ingot/gem per selection; beam clearance required.", layers.iter().rev().map(ToString::to_string).collect::<Vec<_>>().join(", "), blocks / 64, blocks % 64, blocks * 9, count as i64 * 5, count as i64 * 3))
}
pub fn xp_at_level(level: i32) -> UtilityResult<i64> {
    require((0..=MAX_LEVEL).contains(&level), "Failed requirement.")?; let l = level as i64;
    Ok(if level <= 16 { l * l + 6 * l } else if level <= 31 { (5 * l * l - 81 * l + 720) / 2 } else { (9 * l * l - 325 * l + 4440) / 2 })
}
pub fn xp_to_next(level: i32) -> UtilityResult<i64> {
    require((0..=MAX_LEVEL).contains(&level), "Failed requirement.")?;
    let l = level as i64; Ok(if level <= 15 { 2 * l + 7 } else if level <= 30 { 5 * l - 38 } else { 9 * l - 158 })
}
pub fn level_at_xp(points: i64) -> UtilityResult<i32> {
    require((0..=xp_at_level(MAX_LEVEL)?).contains(&points), "Failed requirement.")?;
    let (mut low, mut high) = (0, MAX_LEVEL);
    while low < high { let mid = low + (high - low + 1) / 2; if xp_at_level(mid)? <= points { low = mid; } else { high = mid - 1; } }
    Ok(low)
}
#[derive(Debug, PartialEq, Eq)]
pub struct RepairEstimate { pub prior: i64, pub total: i32, pub consumed: i32, pub repaired: i32 }
pub fn repair(left: i32, right: i32, work: i32) -> UtilityResult<RepairEstimate> {
    require(left >= 0 && right >= 0 && work >= 0, "Penalties and supplied work must be nonnegative signed integers")?;
    let prior = left as i64 + right as i64;
    Ok(RepairEstimate { prior, total: if work == 0 { 0 } else { (prior + work as i64).min(i32::MAX as i64) as i32 }, consumed: 0, repaired: 0 })
}
pub fn material_repair(damage: i32, durability: i32, materials: i32, left: i32, right: i32) -> UtilityResult<RepairEstimate> {
    require((1..=1_000_000).contains(&durability) && (0..=durability).contains(&damage) && (0..=1_000_000).contains(&materials), "Failed requirement.")?;
    let quarter = durability / 4;
    let used = if quarter == 0 { 0 } else { materials.min((damage + quarter - 1) / quarter) };
    let mut estimate = repair(left, right, used)?;
    estimate.consumed = used; estimate.repaired = damage.min(used * quarter); Ok(estimate)
}
fn repair_text(a: &[&str]) -> UtilityResult<String> {
    let n = |i| integer(a[i], 0, i32::MAX);
    let e = match (a.first().copied(), a.len()) {
        (Some("prior"), 4) => repair(n(1)?, n(2)?, n(3)?)?,
        (Some("material"), 6) => material_repair(n(1)?, n(2)?, n(3)?, n(4)?, n(5)?)?,
        _ => return Err("Use prior leftPenalty rightPenalty suppliedWorkLevels | material damage maxDurability materials leftPenalty rightPenalty".into()),
    };
    Ok(if e.total == 0 { "No output; estimated cost 0 levels\nNo work performed; penalties unchanged; no materials consumed.".into() } else {
        format!("Estimated cost: {} levels{}\nPrior-work subtotal {}; {} materials; {} durability repaired.\nAssumes valid ingredients or supplied work cost; no enchantment-combine, rename or eligibility calculation. Levels, not XP points.", e.total, if e.total >= 40 { " (too expensive in Survival)" } else { "" }, e.prior, e.consumed, e.repaired)
    })
}

/// Java int products wrap before long promotion; java.util.Random's rejection loop matters.
pub fn slime(seed: i64, x: i32, z: i32) -> bool {
    let mixed = seed.wrapping_add(x.wrapping_mul(x).wrapping_mul(4987142) as i64)
        .wrapping_add(x.wrapping_mul(5947611) as i64)
        .wrapping_add((z.wrapping_mul(z) as i64).wrapping_mul(4392871))
        .wrapping_add(z.wrapping_mul(389711) as i64) ^ 987234911;
    let mut state = (mixed as u64 ^ 0x5deece66d) & ((1 << 48) - 1);
    loop {
        state = (state.wrapping_mul(0x5deece66d).wrapping_add(11)) & ((1 << 48) - 1);
        let bits = (state >> 17) as i32; let value = bits % 10;
        if bits.wrapping_sub(value).wrapping_add(9) >= 0 { return value == 0; }
    }
}
pub fn color_distance(rgb: u32, candidate: u32) -> UtilityResult<i32> {
    require(rgb <= 0xffffff && candidate <= 0xffffff, "Failed requirement.")?;
    Ok([16, 8, 0].iter().map(|s| { let d = ((rgb >> s) & 255) as i32 - ((candidate >> s) & 255) as i32; d * d }).sum())
}
pub fn wire(strength: i32, steps: i32) -> UtilityResult<i32> {
    require((0..=15).contains(&strength) && (0..=1_000_000).contains(&steps), "Failed requirement.")?; Ok((strength - steps).max(0))
}
pub fn comparator(rear: i32, side: i32, subtract: bool) -> UtilityResult<i32> {
    require((0..=15).contains(&rear) && (0..=15).contains(&side), "Failed requirement.")?;
    Ok(if subtract { (rear - side).max(0) } else if rear >= side { rear } else { 0 })
}
pub fn container(slots: &[(i32, i32)]) -> UtilityResult<i32> {
    require((1..=4096).contains(&slots.len()), "Supply all slots, including empty; 1..4096 slots")?;
    require(slots.iter().all(|&(n, cap)| (1..=99).contains(&cap) && (0..=cap).contains(&n)), "Slots use count/max, max=1..99; count=0..max")?;
    let mut sum = 0_f32;
    for &(n, cap) in slots { sum += n as f32 / cap as f32; }
    let fullness = sum / slots.len() as f32;
    Ok(if fullness == 0. { 0 } else { (fullness * 14.).floor() as i32 + 1 })
}
fn redstone(a: &[&str]) -> UtilityResult<String> {
    match a.first().copied() {
        Some("wire") => { arity(a, 3)?; Ok(format!("Output={}. DustSteps counts attenuation after the first powered dust; no repeaters/branches modeled.", wire(integer(a[1], 0, 15)?, integer(a[2], 0, 1_000_000)?)?)) }
        Some("compare" | "subtract") => { arity(a, 3)?; Ok(format!("Output={}; side is max(left,right). Comparator delay=1 rt (2 game ticks).", comparator(integer(a[1], 0, 15)?, integer(a[2], 0, 15)?, a[0] == "subtract")?)) }
        Some("container") => {
            arity(a, 2)?; let slots: Vec<_> = a[1].split(',').collect(); require(slots.len() <= 4096, "Failed requirement.")?;
            let parsed = slots.iter().map(|s| { let p: Vec<_> = s.split('/').collect(); arity(&p, 2)?; Ok((integer(p[0], 0, 99)?, integer(p[1], 1, 99)?)) }).collect::<UtilityResult<Vec<_>>>()?;
            Ok(format!("Comparator signal={}; ordinary inventory fullness only, all slots supplied. Per-slot max=min(container limit,item max); excludes special block outputs (books, cauldrons, etc.).", container(&parsed)?))
        }
        Some("repeater") => {
            arity(a, 2)?; let values: Vec<_> = a[1].split(',').collect(); require((1..=4096).contains(&values.len()), "Failed requirement.")?;
            let rt = values.iter().map(|s| integer(s, 1, 4).map(i64::from)).collect::<UtilityResult<Vec<_>>>()?.iter().sum::<i64>();
            Ok(format!("Chain delay={rt} rt = {} game ticks = {}s at 20 TPS. Each powered repeater restores signal to 15; no locking/pulse simulation.", rt * 2, java_double(rt as f64 / 10.)))
        }
        _ => Err("Use wire, compare, subtract, container, repeater".into()),
    }
}
pub fn armor(damage: f64, armor: f64, toughness: f64, epf: f64, kind: &str) -> UtilityResult<f64> {
    require([(damage, 1e9), (armor, 30.), (toughness, 20.), (epf, 20.)].iter().all(|&(v, max)| v.is_finite() && (0.0..=max).contains(&v)), "Failed requirement.")?;
    require(matches!(kind, "physical" | "bypass" | "bypass_all"), "Type: physical, bypass (armor only), bypass_all (armor + enchantments)")?;
    let effective = (armor * 0.2).max(20_f64.min(armor - damage / (2. + toughness / 4.)));
    let armored = if kind == "physical" { damage * (1. - effective / 25.) } else { damage };
    Ok(if kind == "bypass_all" { armored } else { armored * (1. - epf / 25.) })
}

fn hint(tool: &Tool, reason: Option<&str>) -> Answer {
    Answer { title: format!("Try: {}", tool.palette_example), detail: format!("{}{} · Enter inserts example", reason.map(|s| format!("{s} · ")).unwrap_or_default(), tool.syntax), copy: None, example: Some(tool.palette_example.into()), native: None }
}
fn duration_unit(s: &str) -> Option<&'static str> {
    Some(match s {
        "tick" | "ticks" | "game tick" | "game ticks" => "tick", "rt" | "redstone tick" | "redstone ticks" => "rt",
        "s" | "second" | "seconds" => "s", "m" | "minute" | "minutes" => "m", "h" | "hour" | "hours" => "h", "day" | "days" => "day", _ => return None,
    })
}
fn unit_label(s: &str) -> &str { match s { "tick" => "game ticks", "rt" => "redstone ticks", "s" => "seconds", "m" => "minutes", "h" => "hours", _ => "Minecraft days" } }
fn decimal(s: &str) -> bool {
    let s = s.strip_prefix('+').unwrap_or(s);
    let mut p = s.split('.'); let w = p.next().unwrap_or("");
    !w.is_empty() && w.bytes().all(|b| b.is_ascii_digit()) && p.next().is_none_or(|f| !f.is_empty() && f.bytes().all(|b| b.is_ascii_digit())) && p.next().is_none()
}
fn digits(s: &str) -> bool { !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()) }
fn starts_number(s: &str, plus: bool) -> bool {
    s.chars().next().is_some_and(|c| c == '-' || (plus && c == '+') || java_long(&s[..c.len_utf8()]).is_some())
}
fn vanilla_potion(s: &str) -> bool {
    let s = s.split_once('@').map_or(s, |(_, s)| s);
    let s = s.strip_prefix("minecraft:").unwrap_or(s);
    let base = ["water", "mundane", "thick", "awkward", "night_vision", "invisibility", "leaping", "fire_resistance", "swiftness", "slowness", "water_breathing", "healing", "harming", "poison", "regeneration", "strength", "weakness", "luck", "turtle_master", "slow_falling", "wind_charged", "weaving", "oozing", "infested"];
    base.contains(&s) || s.strip_prefix("long_").is_some_and(|p| ["night_vision", "invisibility", "leaping", "fire_resistance", "swiftness", "slowness", "water_breathing", "poison", "regeneration", "strength", "weakness", "turtle_master", "slow_falling"].contains(&p)) || s.strip_prefix("strong_").is_some_and(|p| ["leaping", "swiftness", "slowness", "healing", "harming", "poison", "regeneration", "strength", "turtle_master"].contains(&p))
}
fn valid_native(id: &str, text: &str) -> bool {
    if id == "map" {
        let a: Vec<_> = text.split(' ').collect();
        let color = a[0].strip_prefix('#').is_some_and(|s| s.len() == 6 && s.bytes().all(|b| b.is_ascii_hexdigit()));
        return color && match &a[1..] { [] => true, [s] => digits(s) || ["base", "low", "normal", "high", "lowest"].contains(s), [n, shade] => digits(n) && ["base", "low", "normal", "high", "lowest"].contains(shade), _ => false };
    }
    if text.encode_utf16().count() > 256 { return false; }
    let body = if let Some((item, potion)) = text.split_once('@') { if !["potion", "splash_potion", "lingering_potion"].contains(&item) { return false; } potion } else { text };
    let (namespace, path) = body.split_once(':').map_or((None, body), |(n, p)| (Some(n), p));
    let valid = |s: &str, slash: bool| !s.is_empty() && s.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"_.-".contains(&b) || (slash && b == b'/'));
    namespace.is_none_or(|n| valid(n, false)) && valid(path, true)
}

/// Palette recognition only. Ordinary text remains search; errors offer the Java examples.
pub fn evaluate_palette(query: &str) -> Option<Answer> {
    if query.encode_utf16().take(32769).count() > 32768 { return None; }
    let normalized = query.trim_matches(kotlin_space).to_lowercase();
    let text = normalized.split(regex_space).filter(|s| !s.is_empty()).collect::<Vec<_>>().join(" ");
    let text = text.strip_suffix('?').unwrap_or(&text).trim_end_matches(kotlin_space);
    if text.is_empty() || text.starts_with(['!', '/']) { return None; }
    if let Some(c) = evaluate(query) { return Some(Answer { title: c.display.clone(), detail: format!("{} · Enter to copy answer", c.stacks), copy: Some(c.display), example: None, native: None }); }
    if matches!(text, "calculators" | "calculate") { return Some(Answer { title: "Try: 4 level beacon".into(), detail: TOOLS.iter().map(|t| t.palette_example).collect::<Vec<_>>().join(" · "), copy: None, example: Some("4 level beacon".into()), native: None }); }
    if let Some(t) = TOOLS.iter().find(|t| t.id == text || (t.id == "brew" && text == "brew:")) { return Some(hint(t, None)); }
    let a = tokens(text); let body = text.split_once(' ').map_or(text, |(_, s)| s);
    let mut request: Option<UtilityRequest> = None;
    let make = |id: &str, text: &str| Some(UtilityRequest { id: id.into(), text: text.into() });
    // Natural beacon and XP forms are anchored, just like Kotlin's matchEntire.
    if let Some(i) = text.find([' ', '-']) {
        let (n, rest) = (&text[..i], &text[i + 1..]);
        if digits(n) && ["beacon", "beacons", "levelbeacon", "levelbeacons", "level-beacon", "level-beacons", "level beacon", "level beacons", "levels beacon", "levels beacons"].contains(&rest) { request = make("beacon", n); }
    }
    if request.is_none() && a.len() >= 2 && digits(a[0]) && ["xp", "experience", "xp points", "experience points"].contains(&body) { request = make("xp", &format!("points {}", a[0])); }
    if request.is_none() {
        request = if ["block", "chunk", "region"].contains(&a[0]) && a.len() == 3 && starts_number(a[1], false) { make("coords", text) }
        else if a[0] == "map" { if !a.get(1).is_some_and(|s| s.len() == 7 && s.starts_with('#') && s[1..].bytes().all(|b| b.is_ascii_hexdigit())) { return None; } make("map", body) }
        else if let Some(body) = text.strip_prefix("brew:") { make("brew", body.trim_matches(kotlin_space)) }
        else if a[0] == "brew" { if !vanilla_potion(body) { return None; } make("brew", body) }
        else if TOOLS.iter().any(|t| t.id == a[0]) && a.get(1).is_some_and(|s| starts_number(s, true) || ["block", "chunk", "region", "level", "levels", "points", "between", "prior", "material", "wire", "compare", "subtract", "container", "repeater", "overworld", "nether", "to"].contains(s)) { make(a[0], body) }
        else { None };
    }
    let time_text = if request.as_ref().is_some_and(|r| r.id == "time") { request.as_ref().unwrap().text.as_str() } else { text }.to_owned();
    let mut target_unit = None;
    if let Some((n, rest)) = time_text.split_once(' ') {
        let (source, target) = rest.split_once(" to ").map_or((rest, ""), |(s, t)| (s, t));
        if decimal(n) { if let Some(unit) = duration_unit(source) {
            let target = if target.is_empty() { Some("s") } else { duration_unit(target) };
            let Some(target) = target else { return if request.as_ref().is_some_and(|r| r.id == "time") { Some(hint(&TOOLS[1], None)) } else { None }; };
            target_unit = Some(target); request = make("time", &format!("{n} {unit}"));
        } }
    }
    let mut request = request?;
    match request.id.as_str() {
        "portal" => {
            let b = &request.text;
            request.text = if let Some(v) = b.strip_prefix("to overworld ") { format!("nether {v}") }
                else if let Some(v) = b.strip_prefix("to nether ") { format!("overworld {v}") }
                else if let Some(v) = b.strip_suffix(" to overworld") { format!("nether {v}") }
                else if let Some(v) = b.strip_suffix(" to nether") { format!("overworld {v}") }
                else if int(b.split(' ').next().unwrap_or("")).is_ok() { format!("overworld {b}") } else { b.clone() };
        }
        "beacon" => { request.text = request.text.strip_prefix("level ").unwrap_or(&request.text).strip_prefix("levels ").unwrap_or(request.text.strip_prefix("level ").unwrap_or(&request.text)).into(); }
        "xp" if java_long(&request.text).is_some() => request.text = format!("points {}", request.text),
        _ => (),
    }
    let tool = TOOLS.iter().find(|t| t.id == request.id)?;
    if matches!(request.id.as_str(), "map" | "brew") {
        if !valid_native(&request.id, &request.text) { return Some(hint(tool, None)); }
        return Some(Answer { title: format!("{}: {}", if request.id == "map" { "Map-color matches" } else { "Brewing path" }, request.text), detail: "Enter to calculate from native local data; not server datapacks. Enter again copies result.".into(), copy: None, example: None, native: Some(request) });
    }
    let output = match calculate(&request.id, &request.text) { Ok(s) => s, Err(e) => return Some(hint(tool, Some(&e))) };
    let lines: Vec<_> = output.lines().collect();
    let title = match request.id.as_str() {
        "time" => { let unit = target_unit.unwrap_or("s"); format!("{} {}", lines.iter().find_map(|s| s.strip_prefix(&format!("{unit}="))).unwrap_or(""), unit_label(unit)) }
        "beacon" => lines[1].split_once(": ").unwrap().1.split(" (").next().unwrap().into(),
        "coords" => lines.iter().find(|s| s.starts_with("Region file:")).unwrap().split(';').next().unwrap().to_string(),
        "portal" => lines[0].split("; floored").next().unwrap().trim_start_matches("Target ").into(),
        "slime" => format!("Chunk {}: {}", request.text.split(' ').skip(1).collect::<Vec<_>>().join(", "), if output.contains("slime=true") { "slime chunk" } else { "not a slime chunk" }),
        _ => lines[0].split(". No partial").next().unwrap().split(". DustSteps").next().unwrap().into(),
    };
    let detail = match request.id.as_str() {
        "beacon" => { let (level, count) = request.text.split_once(' ').unwrap_or((&request.text, "1")); format!("{level} levels · {count} independent pyramids · {}", lines[1].split_once("; ").unwrap().1) }
        "portal" => format!("Source: {} · Y unchanged; supplied portals only; linking estimate. Reverse: portal nether 100 64 -100", request.text.split(';').next().unwrap()),
        "slime" => format!("Java edition · supplied seed {} · not a spawn guarantee", request.text.split(' ').next().unwrap()),
        "time" => format!("{time_text} · nominal 20 TPS; 1 redstone tick = 2 game ticks"),
        "armor" => "Java vanilla estimate · health points, not hearts · no Resistance, absorption or shield".into(),
        _ => lines.get(1).map(|s| s.to_string()).unwrap_or_else(|| format!("Example: {}", tool.palette_example)),
    };
    Some(Answer { title, detail: format!("{detail} · Enter to copy answer"), copy: Some(output), example: None, native: None })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn utility_golden_outputs_and_boundaries() {
        assert_eq!(coordinates("block", -1, -513).unwrap(), "X: block=-1..-1; chunk=-1..-1; region=-1..-1; local block=15; local chunk=31\nZ: block=-513..-513; chunk=-33..-33; region=-2..-2; local block=15; local chunk=31\nRegion file: r.-1.-2.mca; ranges inclusive; local values at range start.");
        assert!(coordinates("region", 4_194_304, 0).is_err());
        assert_eq!(calculate("coords", "block ١ -２").unwrap(), coordinates("block", 1, -2).unwrap());
        assert_eq!(calculate("xp", "points 1395").unwrap(), "Level 30 + 0/112 points; total=1395");
        assert_eq!(calculate("xp", "level 0").unwrap(), "Level 0 starts at 0 points; next level needs 7 points. No partial bar assumed.");
        for level in [0, 15, 16, 17, 30, 31, 32, MAX_LEVEL - 1] {
            let p = xp_at_level(level).unwrap(); let next = xp_to_next(level).unwrap();
            assert_eq!(xp_at_level(level + 1).unwrap() - p, next);
            assert_eq!(level_at_xp(p).unwrap(), level); assert_eq!(level_at_xp(p + next - 1).unwrap(), level);
        }
        assert_eq!(xp_at_level(MAX_LEVEL).unwrap(), 4_499_837_502_220);
        assert_eq!(level_at_xp(xp_at_level(MAX_LEVEL).unwrap()).unwrap(), MAX_LEVEL);
        assert_eq!(calculate("repair", "material 900 1561 4 3 1").unwrap(), "Estimated cost: 7 levels\nPrior-work subtotal 4; 3 materials; 900 durability repaired.\nAssumes valid ingredients or supplied work cost; no enchantment-combine, rename or eligibility calculation. Levels, not XP points.");
        assert_eq!(repair(i32::MAX, i32::MAX, 1).unwrap().total, i32::MAX);
        assert_eq!(material_repair(3, 3, 100, 9, 9).unwrap().total, 0);
        assert!(beacon(4, 1_000_000).unwrap().contains("164000000 mineral blocks"));
        assert_eq!(container(&[(64, 64), (32, 64), (0, 64)]).unwrap(), 8);
        assert_eq!(container(&[(0, 64)]).unwrap(), 0); assert_eq!(container(&[(1, 1); 4096]).unwrap(), 15);
        assert!(container(&[(2, 1)]).is_err()); assert!(container(&[]).is_err());
        assert_eq!(wire(15, 1_000_000).unwrap(), 0); assert_eq!(comparator(5, 5, false).unwrap(), 5);
        assert_eq!(comparator(5, 6, false).unwrap(), 0); assert_eq!(comparator(5, 6, true).unwrap(), 0);
        assert_eq!(calculate("redstone", "repeater 1,2,3,4").unwrap(), "Chain delay=10 rt = 20 game ticks = 1.0s at 20 TPS. Each powered repeater restores signal to 15; no locking/pulse simulation.");
        assert_eq!(armor(20., 20., 8., 4., "physical").unwrap(), 6.72);
        assert_eq!(armor(20., 20., 8., 4., "bypass").unwrap(), 16.8);
        assert_eq!(armor(20., 20., 8., 4., "bypass_all").unwrap(), 20.);
        assert_eq!(finite("0x1.4p4D", 0., 30.).unwrap(), 20.);
        assert_eq!(color_distance(0, 0xffffff).unwrap(), 195075);
        for (id, input) in [("coords", "block 2147483648 0"), ("xp", "between 30 29"), ("xp", "points 4499837502221"), ("slime", "9223372036854775808 0 0"), ("armor", "NaN 20 8 4 physical"), ("armor", "20 20 8 4 unknown"), ("redstone", "container 64/0"), ("beacon", "4 0"), ("repair", "material 10 9 2 0 0")] { assert!(calculate(id, input).is_err(), "{id}: {input}"); }
    }
    #[test]
    fn exact_decimal_time_rounding() {
        assert!(time("0.000000001", "tick").unwrap().starts_with("tick=0.000000001\nrt=0.0000000005\ns=0.00000000005\nm=0.000000000001\nh=0\nday=0"));
        assert!(time("+1000000000000000", "tick").unwrap().starts_with("tick=1000000000000000\n"));
        assert!(time("1", "tick").unwrap().contains("h=0.000013888889"));
        for bad in ["-1", "1e2", ".1", "1.", "1.0000000000", "10000000000000000", "1000000000000000.1", "1.2.3", "+", ""] { assert!(time(bad, "tick").is_err(), "{bad}"); }
        assert!(time("1", "seconds").is_err()); assert!(time("1000000000000000", "rt").is_err());
    }
    #[test]
    fn portal_floor_radius_and_unresolved_ties() {
        let output = calculate("portal", "overworld -1 64 -9; B nether -1 68 -2; A nether -1 60 -2; C nether 15 64 -2; outside nether 16 64 -2").unwrap();
        assert!(output.starts_with("Target nether: x=-0.125 y=64 z=-1.125; floored block=-1,64,-2"));
        assert!(output.contains("Estimated winner=A; 2 competing")); // lower Y breaks equal distance
        assert!(!output.contains("outside: squared"));
        let tied = calculate("portal", "overworld 0 64 0; B nether 1 64 0; A nether -1 64 0").unwrap();
        assert!(tied.contains("UNRESOLVED TIE: A, B"));
        assert!(calculate("portal", "overworld 0 64 0").unwrap().contains("No supplied candidate"));
        assert!(calculate("portal", "overworld 0 64 0;").is_err());
        assert!(calculate("portal", "overworld 0 64 0; A nether 0 64 0; A nether 1 64 1").is_err());
        assert!(calculate("portal", "end 0 64 0").is_err());
    }
    #[test]
    fn palette_recognition_results_and_native_handoff() {
        for (query, title) in [("100 redstone ticks to seconds", "10 seconds"), ("4 level beacon", "164 mineral blocks"), ("1395 xp points", "Level 30 + 0/112 points; total=1395"), ("chunk -1 -33", "Region file: r.-1.-2.mca"), ("portal to nether -1 64 -9", "nether: x=-0.125 y=64 z=-1.125")] {
            let a = evaluate_palette(query).unwrap(); assert_eq!(a.title, title); assert!(a.copy.is_some()); assert!(a.detail.ends_with(" · Enter to copy answer"));
        }
        for query in ["hello", "map apples", "brew unknown", "coords hello", "!xp 1", "/xp 1", "1 tick to nonsense"] { assert!(evaluate_palette(query).is_none(), "{query}"); }
        let native = evaluate_palette("brew: custom:potion").unwrap().native.unwrap(); assert_eq!(native, UtilityRequest { id: "brew".into(), text: "custom:potion".into() });
        assert!(evaluate_palette("map #ffffff high").unwrap().native.is_some()); // Java syntax accepts; native validation rejects missing count
        assert!(evaluate_palette("map #ffffff 10 invalid").unwrap().example.is_some());
        assert!(evaluate_palette("beacon 5").unwrap().detail.starts_with("Expected integer 1..4: 5"));
        assert!(evaluate_palette("time 1 tick to nonsense").unwrap().example.is_some());
        assert_eq!(evaluate_palette("TIME 100 RT?").unwrap().title, "10 seconds");
        assert_eq!(evaluate_palette("2 + 3 * 4").unwrap().copy.as_deref(), Some("14"));
        assert!(evaluate_palette(&"x".repeat(32769)).is_none());
    }

    #[test]
    fn palette_java_tool_examples_and_non_requests() {
        for tool in TOOLS {
            let example = evaluate_palette(tool.id).unwrap();
            assert_eq!(example.example.as_deref(), Some(tool.palette_example));
            assert!(example.copy.is_none() && example.native.is_none());
            let answer = evaluate_palette(tool.palette_example).unwrap();
            assert!(answer.example.is_none(), "{}", tool.id);
            if matches!(tool.id, "map" | "brew") {
                assert_eq!(answer.native.unwrap().id, tool.id);
                assert!(answer.copy.is_none());
            } else { assert!(answer.copy.is_some(), "{}", tool.id); }
        }
        for search in ["brew a@b@water", "brew potion stand", "xp ²", "block Ⅳ 2", "map block", "map #80a", "!mod:minecraft beacon"] {
            assert!(evaluate_palette(search).is_none(), "{search}");
        }
        for invalid in ["brew: a@b@water", "map #80a060 invalid", "time 1e99 s", "slime 9223372036854775808 0 0"] {
            let answer = evaluate_palette(invalid).unwrap();
            assert!(answer.example.is_some() && answer.copy.is_none() && answer.native.is_none());
        }
        assert_eq!(evaluate_palette("map #80A060").unwrap().native.unwrap().text, "#80a060");
        assert_eq!(evaluate_palette("xp ١٣٩٥").unwrap().copy, evaluate_palette("1395 xp").unwrap().copy);
    }

    #[test]
    fn java_examples_and_precedence() {
        for (input, value) in [("2 + 3 * (4 - 1)", 11.0), ("-2^2", -4.0),
            ("2^3^2", 512.0), ("1e2 / 4 + 5 % 2", 26.0),
            ("2^-2", 0.25), ("-7%3", -1.0), ("7%-3", 1.0)] {
            assert_eq!(evaluate(input).unwrap().value, value, "{input}");
        }
    }

    #[test]
    fn stacks_and_formatting() {
        for (input, display, stacks) in [("130", "130", "2 stacks + 2"),
            ("-65.5", "-65.5", "-1 stacks + -1.5"), ("0.5", "0.5", "0 stacks + 0.5"),
            ("-0", "0", "0 stacks + 0"), ("1e-7", "0.0000001", "0 stacks + 0.0000001")] {
            let result = evaluate(input).unwrap();
            assert_eq!((result.display.as_str(), result.stacks.as_str()), (display, stacks));
        }
    }

    #[test]
    fn rejects_invalid_and_out_of_bounds_intermediates() {
        for input in ["", " ", "hello", "1/0", "1/-0", "0%0", "2(3)", "NaN", "1e16",
            "9^999", "1 +", "1e", "1..2", "(-1)^.5", "1000000000000000+1-1"] {
            assert!(evaluate(input).is_none(), "{input}");
        }
        assert_eq!(evaluate("1e15").unwrap().value, 1e15);
        assert!(evaluate(&"1".repeat(513)).is_none());
        assert!(evaluate(&format!("{}1{}", "(".repeat(63), ")".repeat(63))).is_some());
        assert!(evaluate(&format!("{}1{}", "(".repeat(64), ")".repeat(64))).is_none());
        assert!(evaluate(&format!("{}1", "+".repeat(63))).is_some());
        assert!(evaluate(&format!("{}1", "+".repeat(64))).is_none());
        assert!(evaluate(&format!("1{}", " ".repeat(511))).is_some());
        assert!(evaluate(&format!("1{}", " ".repeat(512))).is_none());
        assert!(evaluate("\u{a0}1\u{2003}").is_some());
        assert!(evaluate("\u{85}1").is_none());
    }
}
