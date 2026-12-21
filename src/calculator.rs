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

#[cfg(test)]
mod tests {
    use super::*;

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
