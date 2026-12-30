//! Java 1.5 search grammar. Metadata is owned; no SDK access during filtering.

pub const EXAMPLES: &[(&str, &str)] = &[
    ("mod:<namespace>", "!mod:minecraft food"),
    ("tool:<type>", "!tool:pickaxe stone"),
    ("tier:<material>", "!tier:iron sword"),
    ("light:<comparison>", "!light:>=12 torch"),
    ("stack:<comparison>", "!stack:>=16"),
    ("durability:<comparison>", "!durability:<100"),
    ("tag:<tag>", "!tag:logs"),
    ("color:<name>", "!color:red"),
    ("is:food | is:enchanted", "!is:food"),
];
const FIELDS: &[&str] = &[
    "mod",
    "tool",
    "tier",
    "light",
    "stack",
    "durability",
    "tag",
    "color",
    "is",
];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SearchOperator {
    pub field: String,
    pub value: String,
    pub excluded: bool,
}

#[derive(Debug, Default, PartialEq, Eq)]
pub struct ParsedSearch {
    pub text: String,
    pub operators: Vec<SearchOperator>,
    pub error: Option<String>,
}

pub fn parse(query: &str) -> ParsedSearch {
    let Some(source) = query.strip_prefix('!') else {
        return ParsedSearch {
            text: query.into(),
            ..Default::default()
        };
    };
    let mut parsed = ParsedSearch::default();
    let mut text = Vec::new();
    for raw in source.split_whitespace() {
        let excluded = raw.starts_with('-');
        let body = raw.strip_prefix('-').unwrap_or(raw);
        let (field, value) = body.split_once(':').unwrap_or(("", ""));
        let field = field.to_lowercase();
        if !FIELDS.contains(&field.as_str()) {
            text.push(raw);
            continue;
        }
        let value = value.to_lowercase();
        let error = if value.is_empty() {
            Some(format!("{field}: needs a value"))
        } else if matches!(field.as_str(), "light" | "stack" | "durability") {
            match comparison(&value) {
                None => Some(format!("{field}: invalid number")),
                Some((_, n)) if field == "light" && n > 15.0 => {
                    Some("light: must be between 0 and 15".into())
                }
                _ => None,
            }
        } else if field == "is" && !matches!(value.as_str(), "food" | "enchanted") {
            Some("is: supports food or enchanted".into())
        } else {
            None
        };
        if error.is_some() {
            parsed.error = error;
            break;
        }
        parsed.operators.push(SearchOperator {
            field,
            value,
            excluded,
        });
    }
    parsed.text = text.join(" ");
    parsed
}

fn decimal(number: &str) -> Option<f64> {
    let digits = |part: &str| !part.is_empty() && part.bytes().all(|b| b.is_ascii_digit());
    let mut parts = number.split('.');
    if !digits(parts.next()?) || !parts.next().is_none_or(digits) || parts.next().is_some() {
        return None;
    }
    number.parse::<f64>().ok().filter(|n| n.is_finite())
}

fn comparison(expression: &str) -> Option<(&str, f64)> {
    let op = ["<=", ">=", "<", ">", "="]
        .into_iter()
        .find(|op| expression.starts_with(op))
        .unwrap_or("");
    Some((op, decimal(&expression[op.len()..])?))
}

fn compare(actual: &str, expression: &str) -> bool {
    let (Some(actual), Some((op, expected))) = (decimal(actual), comparison(expression)) else {
        return false;
    };
    match op {
        "<=" => actual <= expected,
        ">=" => actual >= expected,
        "<" => actual < expected,
        ">" => actual > expected,
        _ => actual == expected,
    }
}

pub fn matches(id: &str, metadata: &[String], operators: &[SearchOperator]) -> bool {
    operators.iter().all(|op| {
        let found = if op.field == "mod" {
            // Raw item id, or a catalog entry id such as `block:create:brass_block`.
            id.rsplit(':').nth(1).unwrap_or("minecraft") == op.value
        } else {
            metadata.iter().any(|value| {
                let Some((field, actual)) = value.split_once(':') else {
                    return false;
                };
                if field != op.field {
                    return false;
                }
                match field {
                    "tool" | "color" => actual.contains(&op.value),
                    "tier" | "is" => actual == op.value,
                    "tag" => actual.split(',').any(|tag| tag == op.value),
                    "light" | "stack" | "durability" => compare(actual, &op.value),
                    _ => false,
                }
            })
        };
        found != op.excluded
    })
}

/// Replacement range ends at the caret: completing mid-query preserves the suffix.
pub fn completions(query: &str, cursor: usize) -> (std::ops::Range<usize>, Vec<String>) {
    let Some(prefix) = query.get(..cursor).filter(|s| s.starts_with('!')) else {
        return (0..0, Vec::new());
    };
    let raw = prefix
        .rsplit(char::is_whitespace)
        .next()
        .unwrap_or_default();
    let start = cursor - raw.len();
    let bang = if start == 0 { "!" } else { "" };
    let body = raw.strip_prefix(bang).unwrap_or(raw);
    let negative = if body.starts_with('-') { "-" } else { "" };
    let token = body.strip_prefix('-').unwrap_or(body);
    let candidates = if let Some((field, prefix)) = token.split_once(':') {
        let values: &[&str] = match field.to_ascii_lowercase().as_str() {
            "tool" => &["pickaxe", "axe", "shovel", "hoe"],
            "tier" => &["wooden", "stone", "copper", "iron", "diamond", "netherite"],
            "is" => &["food", "enchanted"],
            _ => &[],
        };
        let prefix = prefix.to_ascii_lowercase();
        values
            .iter()
            .filter(|v| v.starts_with(&prefix))
            .map(|v| format!("{bang}{negative}{field}:{v}"))
            .collect()
    } else {
        let token = token.to_ascii_lowercase();
        let prefix = if FIELDS.iter().any(|f| f.starts_with(&token)) {
            &token[..]
        } else {
            ""
        };
        FIELDS
            .iter()
            .filter(|f| f.starts_with(prefix))
            .map(|f| format!("{bang}{negative}{f}:"))
            .collect()
    };
    (start..cursor, candidates)
}

/// Valid operators show results, not an exact-match completion row.
pub fn suggestions(query: &str, cursor: usize) -> Vec<String> {
    let (range, values) = completions(query, cursor);
    let raw = &query[range];
    // Java's fallback is for explicit Tab only, never replace free-text search results with it.
    if matches!(raw, "" | "-")
        || values
            .iter()
            .any(|v| v.eq_ignore_ascii_case(raw) && !v.ends_with(':'))
    {
        return Vec::new();
    }
    values
        .into_iter()
        .filter(|v| {
            v.get(..raw.len())
                .is_some_and(|s| s.eq_ignore_ascii_case(raw))
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn java_grammar_errors_and_partial_parse() {
        assert_eq!(parse("mod:create").text, "mod:create");
        assert!(parse(" !mod:create").operators.is_empty());
        let p = parse("!MOD:Create -tool:AXE unknown:yes 雪");
        assert_eq!(p.text, "unknown:yes 雪");
        assert_eq!(p.operators[0].value, "create");
        assert!(p.operators[1].excluded);
        for (query, error) in [
            ("!light:", "light: needs a value"),
            ("!light:16", "light: must be between 0 and 15"),
            ("!light:>=15.1", "light: must be between 0 and 15"),
            ("!stack:1e2", "stack: invalid number"),
            ("!durability:-1", "durability: invalid number"),
            ("!stack:1.", "stack: invalid number"),
            ("!stack:.5", "stack: invalid number"),
            ("!stack:1.2.3", "stack: invalid number"),
            ("!stack:NaN", "stack: invalid number"),
            ("!is:armor", "is: supports food or enchanted"),
        ] {
            assert_eq!(parse(query).error.as_deref(), Some(error), "{query}");
        }
        let p = parse("!mod:create stone light:bad ignored");
        assert_eq!(p.text, "stone");
        assert_eq!(p.operators.len(), 1);
        assert!(
            parse("!light:<=0 stack:>=16 durability:=100.5")
                .error
                .is_none()
        );
    }

    #[test]
    fn invalid_comparisons_stop_even_when_excluded() {
        for value in ["==1", "=>2", "<>=3", ">=", "-0", "１２", &"9".repeat(400)] {
            let parsed = parse(&format!("!stone -stack:{value} ignored"));
            assert_eq!(parsed.error.as_deref(), Some("stack: invalid number"));
            assert_eq!(parsed.text, "stone");
            assert!(parsed.operators.is_empty());
        }
        for actual in ["NaN", "inf", "-inf", "1e999", "invalid", ""] {
            assert!(!compare(actual, ">0") && !compare(actual, "<1"));
        }
    }

    #[test]
    fn exclusions_negate_any_match_not_each_metadata_value() {
        let metadata = [
            "tag:logs,c:wood".into(),
            "tag:planks".into(),
            "light:0".into(),
        ];
        for id in ["create:oak", "item:create:oak", "block:create:oak"] {
            for query in ["!-mod:create", "!-tag:logs", "!-tag:c:wood", "!-light:<=0"] {
                assert!(
                    !matches(id, &metadata, &parse(query).operators),
                    "{id} {query}"
                );
            }
            let ops = parse("!mod:create -tag:log -durability:>0 -is:food").operators;
            assert!(matches(id, &metadata, &ops));
        }
        for field in ["light:0", "stack:64", "tier:wooden", "tool:axe", "is:food"] {
            assert!(!matches(
                "stone",
                &[],
                &parse(&format!("!{field}")).operators
            ));
            assert!(matches(
                "stone",
                &[],
                &parse(&format!("!-{field}")).operators
            ));
        }
    }

    #[test]
    fn all_fields_comparisons_and_exclusions() {
        let metadata: Vec<_> = [
            "tool:pickaxe",
            "tier:iron",
            "light:14",
            "stack:64",
            "durability:1561",
            "tag:logs,c:wood",
            "color:red",
            "is:food",
            "is:enchanted",
        ]
        .map(String::from)
        .into();
        for query in [
            "!mod:minecraft",
            "!tool:axe tier:iron",
            "!light:14",
            "!light:>=14 light:<=14",
            "!light:>12 light:<15",
            "!stack:=64",
            "!durability:>1000",
            "!tag:logs",
            "!tag:c:wood",
            "!color:re",
            "!is:food is:enchanted",
            "!-mod:create -light:0 -tag:log",
        ] {
            assert!(
                matches("minecraft:stone", &metadata, &parse(query).operators),
                "{query}"
            );
        }
        for query in [
            "!mod:create",
            "!light:15",
            "!light:>14",
            "!light:<14",
            "!stack:16",
            "!tag:log",
            "!-tool:pickaxe",
            "!tier:diamond",
        ] {
            assert!(
                !matches("minecraft:stone", &metadata, &parse(query).operators),
                "{query}"
            );
        }
        assert!(matches(
            "stone",
            &[],
            &parse("!mod:minecraft -is:food").operators
        ));
        assert!(!matches("stone", &[], &parse("!light:0").operators));
        assert!(!matches(
            "stone",
            &["light:NaN".into()],
            &parse("!light:>0").operators
        ));
    }

    #[test]
    fn unicode_caret_is_a_byte_offset_and_never_splits_a_character() {
        let prefix = "!雪🪓\u{3000}";
        let mut query = format!("{prefix}-TiEr:DI 後");
        let cursor = prefix.len() + "-TiEr:DI".len();
        let (range, values) = completions(&query, cursor);
        assert_eq!(range, prefix.len()..cursor);
        assert_eq!(values, ["-TiEr:diamond"]);
        assert_eq!(suggestions(&query, cursor), values);
        query.replace_range(range, &values[0]);
        assert_eq!(query, format!("{prefix}-TiEr:diamond 後"));
        assert_eq!(parse(&query).text, "雪🪓 後");
        for cursor in [0, 2, 5, prefix.len() - 1, usize::MAX] {
            assert_eq!(completions(&query, cursor), (0..0, vec![]));
            assert!(suggestions(&query, cursor).is_empty());
        }
        assert!(suggestions("!雪", "!雪".len()).is_empty());
    }

    #[test]
    fn completion_preserves_bang_exclusion_caret_and_java_fallback() {
        assert_eq!(completions("!", 1).1.len(), 9);
        assert_eq!(completions("!-TO", 4).1, ["!-tool:"]);
        assert_eq!(
            completions("!stone -tier:di suffix", 15),
            (7..15, vec!["-tier:diamond".into()])
        );
        assert_eq!(completions("!is:", 4).1, ["!is:food", "!is:enchanted"]);
        assert_eq!(completions("!nonsense", 9).1.len(), 9);
        assert!(completions("!light:", 7).1.is_empty());
        assert!(suggestions("!tool:axe", 9).is_empty());
        assert!(suggestions("!tool:pickaxe stone", 19).is_empty());
        assert!(suggestions("!stack:64 ", 10).is_empty());
        assert_eq!(suggestions("!-TO", 4), ["!-tool:"]);
        assert!(completions("plain", 5).1.is_empty());
        assert!(completions("!雪", 2).1.is_empty());
    }
}
