//! Java palette fuzzy scoring: lower scores rank first.

fn normalize(text: &str) -> String {
    text.to_lowercase().trim().to_owned()
}

// Match Java's tolerance-banded optimal-string-alignment distance.
fn distance(left: &[u16], right: &[u16], tolerance: usize) -> usize {
    let outside = tolerance + 1;
    let mut before = vec![outside; right.len() + 1];
    let mut prev: Vec<usize> = (0..=right.len()).map(|j| if j <= tolerance { j } else { outside }).collect();
    let mut cur = vec![outside; right.len() + 1];
    for i in 1..=left.len() {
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
    prev[right.len()]
}

fn score_word(query: &str, text: &str) -> Option<i32> {
    if query == text { return Some(0); }
    if text.starts_with(query) { return Some(10); }
    let words: Vec<&str> = text.split(|c: char| !c.is_alphanumeric()).filter(|s| !s.is_empty()).collect();
    if words.contains(&query) { return Some(15); }
    if words.iter().any(|w| w.starts_with(query)) { return Some(20); }
    if text.contains(query) { return Some(30); }

    // Java String indexing and its edit distance operate on UTF-16 code units.
    let q: Vec<u16> = query.encode_utf16().collect();
    let t: Vec<u16> = text.encode_utf16().collect();
    let mut pos = 0;
    let mut first = 0;
    let mut last = 0;
    let mut matched = true;
    for (i, c) in q.iter().enumerate() {
        if let Some(offset) = t[pos..].iter().position(|x| x == c) {
            pos += offset;
            if i == 0 { first = pos; }
            last = pos;
            pos += 1;
        } else { matched = false; break; }
    }
    if matched { return Some(40 + (last - first + 1 - q.len()).min(15) as i32); }
    let tolerance = if q.len() >= 6 { 2 } else if q.len() >= 3 { 1 } else { 0 };
    if tolerance == 0 { return None; }
    let best = words.into_iter().chain(std::iter::once(text)).filter_map(|word| {
        let units: Vec<u16> = word.encode_utf16().collect();
        if q.len().abs_diff(units.len()) <= tolerance { Some(distance(&q, &units, tolerance)) } else { None }
    }).min()?;
    (best <= tolerance).then_some(60 + best as i32)
}

/// Score query words against one field. Lower scores are better.
pub fn score(query: &str, candidate: &str) -> Option<i32> {
    let query = normalize(query);
    let candidate = normalize(candidate);
    query.split_ascii_whitespace().try_fold(0i32, |total, word| {
        score_word(word, &candidate).map(|score| total.saturating_add(score))
    })
}

/// Rank entries using each word's best field score, then favorite, recency, and input order.
/// `recent` is ordered most recent first; duplicate IDs use their first occurrence.
pub fn rank_fields(query: &str, entries: &[(&str, &[&str])], favorites: &[&str], recent: &[&str], limit: usize) -> Vec<(usize, i32)> {
    let query = normalize(query);
    let words: Vec<_> = query.split_ascii_whitespace().collect();
    let mut out: Vec<_> = entries.iter().enumerate().filter_map(|(index, (id, fields))| {
        let fields: Vec<_> = fields.iter().map(|field| normalize(field)).filter(|field| !field.is_empty()).collect();
        let total = words.iter().try_fold(0i32, |total, word| {
            fields.iter().filter_map(|field| score_word(word, field)).min()
                .map(|score| total.saturating_add(score))
        })?;
        Some((index, total, !favorites.contains(id), recent.iter().position(|r| r == id).unwrap_or(usize::MAX)))
    }).collect();
    out.sort_by_key(|&(index, score, favorite, recency)| (score, favorite, recency, index));
    out.into_iter().take(limit).map(|(index, score, _, _)| (index, score)).collect()
}

/// Rank one-field candidates by score, then original index.
pub fn rank(query: &str, candidates: &[&str]) -> Vec<(usize, i32)> {
    let mut out: Vec<_> = candidates.iter().enumerate()
        .filter_map(|(i, candidate)| score(query, candidate).map(|s| (i, s))).collect();
    out.sort_by_key(|&(i, s)| (s, i));
    out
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
    fn ranking_and_ties() {
        assert_eq!(rank("stone", &["red stone", "stone", "stone", "stnoe"]),
            vec![(1, 0), (2, 0), (0, 15), (3, 61)]);
        assert_eq!(rank("", &["z", "a"]), vec![(0, 0), (1, 0)]);
    }
}
