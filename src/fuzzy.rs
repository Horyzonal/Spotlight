//! Java palette fuzzy scoring: lower scores rank first.

use std::collections::BinaryHeap;
use std::ops::Range;
use std::sync::OnceLock;

fn normalize(text: &str) -> String {
    // Kotlin Char.isWhitespace includes the ASCII separators but not NEXT LINE.
    text.trim_matches(|c: char| (c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c))
        .to_lowercase()
}

pub(crate) struct Field {
    text: String,
    words: OnceLock<Vec<Range<usize>>>,
}

impl Field {
    pub(crate) fn new(text: &str) -> Self {
        Self { text: normalize(text), words: OnceLock::new() }
    }

    pub(crate) fn entry<'a>(id: &str, fields: impl Iterator<Item = &'a str>, cancelled: &impl Fn() -> bool) -> Option<Vec<Self>> {
        let mut out = Vec::new();
        let mut has_id = false;
        for text in fields {
            if cancelled() { return None; }
            has_id |= text == id;
            let field = Self::new(text);
            if !field.text.is_empty() { out.push(field); }
        }
        if !has_id && !id.is_empty() { out.push(Self::new(id)); }
        Some(out)
    }

    pub(crate) fn words(&self) -> impl Iterator<Item = &str> {
        let ranges = self.words.get_or_init(|| {
            let mut ranges = Vec::new();
            let mut start = 0;
            for (end, separator) in self.text.match_indices(|c: char| !c.is_alphanumeric()) {
                if start < end { ranges.push(start..end); }
                start = end + separator.len();
            }
            if start < self.text.len() { ranges.push(start..self.text.len()); }
            ranges
        });
        ranges.iter().map(|range| &self.text[range.clone()])
    }
}

#[derive(Debug)]
pub(crate) struct Cancelled;

fn check(cancelled: &impl Fn() -> bool) -> Result<(), Cancelled> {
    if cancelled() { Err(Cancelled) } else { Ok(()) }
}

#[derive(Default)]
struct Scratch {
    units: Vec<u16>,
    rows: [Vec<usize>; 3],
}

// Match Java's tolerance-banded optimal-string-alignment distance.
fn distance(left: &[u16], right: &[u16], tolerance: usize, rows: &mut [Vec<usize>; 3],
            cancelled: &impl Fn() -> bool) -> Result<usize, Cancelled> {
    let outside = tolerance + 1;
    let [mut before, mut prev, mut cur] = rows.each_mut();
    if prev.len() <= right.len() {
        before.resize(right.len() + 1, outside);
        prev.resize(right.len() + 1, outside);
        cur.resize(right.len() + 1, outside);
    }
    for (j, cell) in prev[..=right.len()].iter_mut().enumerate() { *cell = j.min(outside); }
    for i in 1..=left.len() {
        check(cancelled)?;
        let start = 1.max(i.saturating_sub(tolerance));
        let end = right.len().min(i + tolerance);
        cur[0] = if i <= tolerance { i } else { outside };
        if start > 1 { cur[start - 1] = outside; }
        for j in start..=end {
            cur[j] = (cur[j - 1] + 1).min(prev[j] + 1)
                .min(prev[j - 1] + usize::from(left[i - 1] != right[j - 1]));
            if i > 1 && j > 1 && left[i - 1] == right[j - 2] && left[i - 2] == right[j - 1] {
                cur[j] = cur[j].min(before[j - 2] + 1);
            }
        }
        if end < right.len() { cur[end + 1] = outside; }
        std::mem::swap(&mut before, &mut prev);
        std::mem::swap(&mut prev, &mut cur);
    }
    Ok(prev[right.len()])
}

fn score_word(query: &str, q: &[u16], field: &Field, scratch: &mut Scratch,
              cancelled: &impl Fn() -> bool) -> Result<Option<i32>, Cancelled> {
    check(cancelled)?;
    let text = field.text.as_str();
    if query == text { return Ok(Some(0)); }
    if text.starts_with(query) { return Ok(Some(10)); }
    let mut prefix = false;
    for word in field.words() {
        check(cancelled)?;
        if word == query { return Ok(Some(15)); }
        prefix |= word.starts_with(query);
    }
    if prefix { return Ok(Some(20)); }
    if text.contains(query) { return Ok(Some(30)); }

    // Java counts gaps and edits in UTF-16 code units, not UTF-8 bytes.
    let mut matched = 0;
    let mut first = 0;
    for (pos, unit) in text.encode_utf16().enumerate() {
        check(cancelled)?;
        if q[matched] != unit { continue; }
        if matched == 0 { first = pos; }
        matched += 1;
        if matched == q.len() { return Ok(Some(40 + (pos + 1 - first - matched).min(15) as i32)); }
    }
    let tolerance = if q.len() >= 6 { 2 } else if q.len() >= 3 { 1 } else { return Ok(None) };
    let mut best = tolerance + 1;
    for word in field.words().filter(|word| *word != text).chain(std::iter::once(text)) {
        check(cancelled)?;
        // Each UTF-16 unit costs one to three UTF-8 bytes.
        if word.len() + tolerance < q.len() || word.len() > 3 * (q.len() + tolerance) { continue; }
        scratch.units.clear();
        scratch.units.extend(word.encode_utf16());
        if q.len().abs_diff(scratch.units.len()) <= tolerance {
            best = best.min(distance(q, &scratch.units, tolerance, &mut scratch.rows, cancelled)?);
            if best == 1 { break; }
        }
    }
    Ok((best <= tolerance).then_some(60 + best as i32))
}

fn query_words(query: &str) -> impl Iterator<Item = (&str, Vec<u16>)> {
    // Java's default Regex("\\s+") includes vertical tab, not Unicode spaces.
    query.split(|c: char| c.is_ascii_whitespace() || c == '\x0b').filter(|w| !w.is_empty())
        .map(|w| (w, w.encode_utf16().collect()))
}

fn score_words(words: &[(&str, Vec<u16>)], fields: &[Field], scratch: &mut Scratch,
               cancelled: &impl Fn() -> bool) -> Result<Option<i32>, Cancelled> {
    let mut total = 0i32;
    for (word, units) in words {
        check(cancelled)?;
        let mut best = i32::MAX;
        for field in fields {
            if let Some(score) = score_word(word, units, field, scratch, cancelled)? {
                best = best.min(score);
                if best == 0 { break; }
            }
        }
        if best == i32::MAX { return Ok(None); }
        total = total.saturating_add(best);
    }
    Ok(Some(total))
}

/// Score query words against one field. Lower scores are better.
pub fn score(query: &str, candidate: &str) -> Option<i32> {
    score_fields(query, &[candidate], || false).unwrap()
}

pub(crate) fn score_fields(query: &str, fields: &[&str], cancelled: impl Fn() -> bool) -> Result<Option<i32>, Cancelled> {
    check(&cancelled)?;
    let query = normalize(query);
    let words: Vec<_> = query_words(&query).collect();
    let fields: Vec<_> = fields.iter().map(|s| Field::new(s)).collect();
    score_words(&words, &fields, &mut Scratch::default(), &cancelled)
}

/// Keep the worst retained match at the root. Snapshot order, never the caller's
/// catalog value, breaks ties even when the same ID appears more than once.
pub(crate) fn rank_by<F: AsRef<[Field]>>(
    query: &str, len: usize, limit: usize, cancelled: impl Fn() -> bool,
    fields: impl Fn(usize) -> Option<F>, priority: impl Fn(usize) -> (bool, usize, usize),
) -> Option<Vec<(usize, i32)>> {
    if limit == 0 { return Some(Vec::new()); }
    if cancelled() { return None; }
    let query = normalize(query);
    let words: Vec<_> = query_words(&query).collect();
    let mut scratch = Scratch::default();
    let mut best = BinaryHeap::new();
    for i in 0..len {
        if cancelled() { return None; }
        let score = if words.is_empty() { 0 } else {
            let Some(score) = score_words(&words, fields(i)?.as_ref(), &mut scratch, &cancelled).ok()? else { continue };
            score
        };
        let (not_favorite, recency, value) = priority(i);
        let hit = (score, not_favorite, recency, i, value);
        if best.len() < limit { best.push(hit); }
        else if hit < *best.peek().unwrap() { *best.peek_mut().unwrap() = hit; }
    }
    if cancelled() { return None; }
    let mut out = Vec::with_capacity(best.len());
    while let Some((score, _, _, _, value)) = best.pop() {
        if cancelled() { return None; }
        out.push((value, score));
    }
    out.reverse();
    Some(out)
}

/// Rank entries by each word's best field (including ID), then favorite, recency, and input order.
/// `recent` is ordered most recent first; duplicate IDs use their first occurrence.
pub fn rank_fields(query: &str, entries: &[(&str, &[&str])], favorites: &[&str], recent: &[&str], limit: usize) -> Vec<(usize, i32)> {
    rank_by(query, entries.len(), limit, || false,
        |i| Field::entry(entries[i].0, entries[i].1.iter().copied(), &|| false),
        |i| {
            let id = entries[i].0;
            (!favorites.contains(&id), recent.iter().position(|&r| r == id).unwrap_or(usize::MAX), i)
        }).unwrap()
}

/// Rank one-field candidates by score, then original index.
pub fn rank(query: &str, candidates: &[&str]) -> Vec<(usize, i32)> {
    rank_by(query, candidates.len(), candidates.len(), || false,
        |i| Some([Field::new(candidates[i])]), |i| (false, 0, i)).unwrap()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn score_tiers() {
        for (q, text, expected) in [
            ("stone", "stone", Some(0)), ("sto", "stone", Some(10)),
            ("stone", "red stone", Some(15)), ("sto", "red stone", Some(20)),
            ("ton", "stone", Some(30)), ("soe", "stone", Some(42)),
            ("stnoe", "stone", Some(61)), ("zz", "stone", None),
            ("stone red", "red stone", Some(25)), (" ", "stone", Some(0)),
        ] { assert_eq!(score(q, text), expected, "{q:?} {text:?}"); }
    }

    #[test]
    fn bounded_distance_long_queries_and_transpositions() {
        assert_eq!(score("stnoe", "stone"), Some(61));
        assert_eq!(score("abcdef", "abdcef"), Some(61));
        assert_eq!(score("abcdef", "abdcfe"), Some(62));
        let query = format!("{}b", "a".repeat(20000));
        let candidate = format!("{}c", "a".repeat(20000));
        assert_eq!(score(&query, &candidate), Some(61));
    }

    #[test]
    fn unicode_and_utf16() {
        assert_eq!(score("É", "éclair"), Some(10));
        assert_eq!(score("宝石", "宝石"), Some(0));
        assert_eq!(score("😀b", "😀xb"), Some(41));
        assert_eq!(score("İ", "i\u{307}stanbul"), Some(10));
    }

    #[test]
    fn fields_favorites_and_recency() {
        let entries: &[(&str, &[&str])] = &[("a", &["red", "stone"]), ("b", &["red stone"]), ("c", &["red stone"])];
        assert_eq!(rank_fields("red stone", entries, &["c"], &["b", "a", "b"], 3), vec![(0, 0), (2, 25), (1, 25)]);
        assert_eq!(rank_fields("", entries, &["c"], &["b", "a", "b"], 2), vec![(2, 0), (1, 0)]);
    }

    #[test]
    fn bounded_ranking_preserves_full_tie_order_at_every_cutoff() {
        let entries: &[(&str, &[&str])] = &[
            ("recent", &["stonework"]), ("plain", &["Stone"]), ("dup", &["stone"]),
            ("other", &["stone"]), ("dup", &[" STONE "]), ("fav", &["stone"]),
            ("fav", &["red stone"]), ("none", &[]), ("both", &["other", "stone"]),
        ];
        let expected = [(8, 0), (5, 0), (2, 0), (4, 0), (3, 0), (1, 0), (0, 10), (6, 15)];
        for limit in (0..=entries.len()).chain([usize::MAX]) {
            let hits = rank_fields(" Stone ", entries, &["fav", "both"], &["dup", "other", "both", "dup"], limit);
            assert_eq!(hits, expected[..limit.min(expected.len())], "limit {limit}");
        }
    }

    #[test]
    fn java_query_separators_and_cross_field_scoring() {
        let fields = ["\u{1c}  RARE\u{a0}", "Gem", "宝石"];
        assert_eq!(score_fields("rare\x0bGEM\t宝石", &fields, || false).unwrap(), Some(0));
        assert_eq!(score_fields("rare\u{a0}gem", &fields, || false).unwrap(), None);
        assert_eq!(score("stone", "stonework-stone"), Some(10));
        assert_eq!(score("stone", "red_stonework-stone"), Some(15));
        assert_eq!(score("ab", "a😀b"), Some(42));
    }

    #[test]
    fn cancellation_inside_a_single_field_and_distance_rows() {
        let calls = std::cell::Cell::new(0);
        let stop = || { calls.set(calls.get() + 1); calls.get() > 20 };
        let prefix = "a".repeat(5000);
        assert!(score_fields(&format!("{prefix}b"), &[&format!("{prefix}c")], stop).is_err());
        assert_eq!(calls.get(), 21);
        calls.set(0);
        assert!(distance(&[1; 64], &[2; 64], 2, &mut Default::default(), &stop).is_err());
        assert_eq!(calls.get(), 21);
    }

    #[test]
    fn cancellation_while_draining_heap_discards_partial_results() {
        let ranked = std::cell::Cell::new(0);
        let checks = std::cell::Cell::new(0);
        let out = rank_by("", 100, 10, || {
            if ranked.get() == 100 { checks.set(checks.get() + 1); }
            checks.get() == 4
        }, |_| None::<Vec<Field>>, |i| {
            ranked.set(i + 1);
            (false, 0, i)
        });
        assert_eq!(out, None);
        assert_eq!(checks.get(), 4);
    }

    #[test]
    fn ranking_and_ties() {
        assert_eq!(rank("stone", &["red stone", "stone", "stone", "stnoe"]),
            vec![(1, 0), (2, 0), (0, 15), (3, 61)]);
        assert_eq!(rank("", &["z", "a"]), vec![(0, 0), (1, 0)]);
    }
}
