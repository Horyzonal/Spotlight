//! Unicode substitutions from the Java ChatFonts chooser; not renderer fonts.

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum ChatFont {
    #[default]
    Normal,
    Superscript,
    Subscript,
    Circled,
    NegativeCircled,
    Squared,
    NegativeSquared,
    RegionalIndicator,
    Inverted,
    Fullwidth,
    SmallCaps,
    Bracketed,
    Bold,
    Italic,
    BoldItalic,
    Script,
    BoldScript,
    DoubleStruck,
    BoldFraktur,
    Sans,
    SansBold,
    Monospace,
    Scribble,
    BigScript,
}

impl ChatFont {
    pub const ALL: [Self; 24] = [
        Self::Normal,
        Self::Superscript,
        Self::Subscript,
        Self::Circled,
        Self::NegativeCircled,
        Self::Squared,
        Self::NegativeSquared,
        Self::RegionalIndicator,
        Self::Inverted,
        Self::Fullwidth,
        Self::SmallCaps,
        Self::Bracketed,
        Self::Bold,
        Self::Italic,
        Self::BoldItalic,
        Self::Script,
        Self::BoldScript,
        Self::DoubleStruck,
        Self::BoldFraktur,
        Self::Sans,
        Self::SansBold,
        Self::Monospace,
        Self::Scribble,
        Self::BigScript,
    ];
    pub const PREVIEW: &str = "The quick brown fox jumps over the lazy dog";

    pub fn label(self) -> &'static str {
        match self {
            Self::Normal => "Normal",
            Self::Superscript => "Superscript",
            Self::Subscript => "Subscript",
            Self::Circled => "Circled",
            Self::NegativeCircled => "Negative circled",
            Self::Squared => "Squared",
            Self::NegativeSquared => "Negative squared",
            Self::RegionalIndicator => "Regional indicator",
            Self::Inverted => "Inverted",
            Self::Fullwidth => "Fullwidth",
            Self::SmallCaps => "Small caps",
            Self::Bracketed => "Bracketed",
            Self::Bold => "Bold",
            Self::Italic => "Italic",
            Self::BoldItalic => "Bold italic",
            Self::Script => "Script",
            Self::BoldScript => "Bold script",
            Self::DoubleStruck => "Double struck",
            Self::BoldFraktur => "Bold fraktur",
            Self::Sans => "Sans",
            Self::SansBold => "Sans bold",
            Self::Monospace => "Monospace",
            Self::Scribble => "Scribble",
            Self::BigScript => "Big script",
        }
    }

    pub fn convert(self, text: &str) -> String {
        let mut out = String::with_capacity(text.len());
        for c in text.chars() {
            out.push(self.map(c));
            if self == Self::Scribble && c.is_ascii_alphabetic() {
                out.push('\u{0338}');
            }
        }
        out
    }

    fn map(self, c: char) -> char {
        let (group, index) = match c {
            'A'..='Z' => (0, c as u32 - 'A' as u32),
            'a'..='z' => (1, c as u32 - 'a' as u32),
            '0'..='9' => (2, c as u32 - '0' as u32),
            _ => return c,
        };
        let (upper, lower, digits) = match self {
            Self::Circled => (0x24B6, 0x24D0, 0),
            Self::NegativeCircled => (0x1F150, 0x1F150, 0),
            Self::Squared => (0x1F130, 0x1F130, 0),
            Self::NegativeSquared => (0x1F170, 0x1F170, 0),
            Self::RegionalIndicator => (0x1F1E6, 0x1F1E6, 0),
            Self::Fullwidth => (0xFF21, 0xFF41, 0xFF10),
            Self::Bracketed => (0, 0x249C, 0),
            Self::Bold => (0x1D400, 0x1D41A, 0x1D7CE),
            Self::Italic => (0x1D434, 0x1D44E, 0),
            Self::BoldItalic => (0x1D468, 0x1D482, 0),
            Self::Script => (0x1D49C, 0x1D4B6, 0),
            Self::BoldScript | Self::BigScript => (0x1D4D0, 0x1D4EA, 0),
            Self::DoubleStruck => (0x1D538, 0x1D552, 0x1D7D8),
            Self::BoldFraktur => (0x1D56C, 0x1D586, 0),
            Self::Sans => (0x1D5A0, 0x1D5BA, 0x1D7E2),
            Self::SansBold => (0x1D5D4, 0x1D5EE, 0x1D7EC),
            Self::Monospace => (0x1D670, 0x1D68A, 0x1D7F6),
            _ => (0, 0, 0),
        };
        let replacements = match self {
            Self::Superscript => "ᴬᴮꟲᴰᴱꟳᴳᴴᴵᴶᴷᴸᴹᴺᴼᴾ-ᴿ-ᵀᵁⱽᵂ---|ᵃᵇᶜᵈᵉᶠᵍʰⁱʲᵏˡᵐⁿᵒᵖ-ʳˢᵗᵘᵛʷˣʸᶻ|⁰¹²³⁴⁵⁶⁷⁸⁹",
            Self::Subscript => "|ₐ---ₑ-----ₖₗₘₙₒₚ-ᵣₛₜᵤᵥ-ₓ--|₀₁₂₃₄₅₆₇₈₉",
            Self::SmallCaps => "|ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘ-ʀꜱᴛᴜᴠᴡ-ʏᴢ",
            Self::Circled => "||⓪①②③④⑤⑥⑦⑧⑨",
            Self::Inverted => "∀𐐒ƆᗡƎℲ⅁HIſꓘ˥WNOԀΌᴚS⊥∩ΛMX⅄Z|ɐqɔpǝɟƃɥᴉɾʞןɯnodbɹsʇnʌʍxʎz|0ƖᄅƐㄣϛ9ㄥ86",
            _ => "",
        };
        let exceptions: &[(char, char)] = match self {
            Self::Italic => &[('h', 'ℎ')],
            Self::Script => &[
                ('B', 'ℬ'),
                ('E', 'ℰ'),
                ('F', 'ℱ'),
                ('H', 'ℋ'),
                ('I', 'ℐ'),
                ('L', 'ℒ'),
                ('M', 'ℳ'),
                ('R', 'ℛ'),
                ('e', 'ℯ'),
                ('g', 'ℊ'),
                ('o', 'ℴ'),
            ],
            Self::DoubleStruck => &[
                ('C', 'ℂ'),
                ('H', 'ℍ'),
                ('N', 'ℕ'),
                ('P', 'ℙ'),
                ('Q', 'ℚ'),
                ('R', 'ℝ'),
                ('Z', 'ℤ'),
            ],
            _ => &[],
        };
        if let Some(&(_, to)) = exceptions.iter().find(|(from, _)| *from == c) {
            return to;
        }
        if !replacements.is_empty() {
            if let Some(to) = replacements
                .split('|')
                .nth(group)
                .and_then(|s| s.chars().nth(index as usize))
                .filter(|to| *to != '-')
            {
                return to;
            }
        }
        let base = [upper, lower, digits][group];
        if base == 0 {
            c
        } else {
            char::from_u32(base + index).unwrap_or(c)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn full_alphabets_and_supplementary_characters() {
        let upper = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        let lower = "abcdefghijklmnopqrstuvwxyz";
        for (font, start) in [
            (ChatFont::NegativeCircled, 0x1F150),
            (ChatFont::Squared, 0x1F130),
            (ChatFont::NegativeSquared, 0x1F170),
            (ChatFont::RegionalIndicator, 0x1F1E6),
        ] {
            let expected: String = (start..start + 26)
                .map(|n| char::from_u32(n).unwrap())
                .collect();
            assert_eq!(font.convert(upper), expected);
            assert_eq!(font.convert(lower), expected);
        }
        assert_eq!(
            ChatFont::Inverted.convert(upper),
            "∀𐐒ƆᗡƎℲ⅁HIſꓘ˥WNOԀΌᴚS⊥∩ΛMX⅄Z"
        );
        assert_eq!(
            ChatFont::Inverted.convert(lower),
            "ɐqɔpǝɟƃɥᴉɾʞןɯnodbɹsʇnʌʍxʎz"
        );
        assert_eq!(
            ChatFont::Bracketed.convert(lower),
            "⒜⒝⒞⒟⒠⒡⒢⒣⒤⒥⒦⒧⒨⒩⒪⒫⒬⒭⒮⒯⒰⒱⒲⒳⒴⒵"
        );
        for font in ChatFont::ALL {
            assert_eq!(font.convert("𝐀😀"), "𝐀😀");
        }
    }

    #[test]
    fn java_substitutions_and_exceptions() {
        for (font, input, expected) in [
            (ChatFont::Normal, "Ab9", "Ab9"),
            (ChatFont::Superscript, "AQSYZaq09", "ᴬQSYZᵃq⁰⁹"),
            (ChatFont::Subscript, "ABaekq09", "ABₐₑₖq₀₉"),
            (ChatFont::Circled, "Az09", "Ⓐⓩ⓪⑨"),
            (ChatFont::NegativeCircled, "Az09", "🅐🅩09"),
            (ChatFont::Squared, "Az09", "🄰🅉09"),
            (ChatFont::NegativeSquared, "Az09", "🅰🆉09"),
            (ChatFont::RegionalIndicator, "Az09", "🇦🇿09"),
            (ChatFont::Inverted, "BZbz19", "𐐒ZqzƖ6"),
            (ChatFont::Fullwidth, "Az09", "Ａｚ０９"),
            (
                ChatFont::SmallCaps,
                "abcdefghijklmnopqrstuvwxyz",
                "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘqʀꜱᴛᴜᴠᴡxʏᴢ",
            ),
            (ChatFont::Bracketed, "Az09", "A⒵09"),
            (ChatFont::Bold, "Az09", "𝐀𝐳𝟎𝟗"),
            (ChatFont::Italic, "Ahz09", "𝐴ℎ𝑧09"),
            (ChatFont::BoldItalic, "Az09", "𝑨𝒛09"),
            (ChatFont::Script, "BEFHILMRego", "ℬℰℱℋℐℒℳℛℯℊℴ"),
            (ChatFont::BoldScript, "Az09", "𝓐𝔃09"),
            (ChatFont::DoubleStruck, "CHNPQRZaz09", "ℂℍℕℙℚℝℤ𝕒𝕫𝟘𝟡"),
            (ChatFont::BoldFraktur, "Az09", "𝕬𝖟09"),
            (ChatFont::Sans, "Az09", "𝖠𝗓𝟢𝟫"),
            (ChatFont::SansBold, "Az09", "𝗔𝘇𝟬𝟵"),
            (ChatFont::Monospace, "Az09", "𝙰𝚣𝟶𝟿"),
            (ChatFont::Scribble, "Az09", "A\u{0338}z\u{0338}09"),
            (ChatFont::BigScript, "Az09", "𝓐𝔃09"),
        ] {
            assert_eq!(font.convert(input), expected, "{font:?}");
        }
        for font in ChatFont::ALL {
            assert_eq!(font.convert(" -_!?é中😀\n"), " -_!?é中😀\n", "{font:?}");
            assert!(!font.convert(ChatFont::PREVIEW).is_empty());
        }
    }
}
