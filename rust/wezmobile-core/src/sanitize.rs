//! Character-level sanitization and script classification helpers for terminal copy/export.

pub(crate) fn is_combining_mark(ch: char) -> bool {
    let cp = ch as u32;
    matches!(
        cp,
        0x0300..=0x036F
            | 0x1AB0..=0x1AFF
            | 0x1DC0..=0x1DFF
            | 0x20D0..=0x20FF
            | 0xFE20..=0xFE2F
    )
}

pub(crate) fn is_exotic_space(ch: char) -> bool {
    matches!(
        ch as u32,
        0x00A0 | 0x1680 | 0x2000..=0x200A | 0x202F | 0x205F
    )
}

pub(crate) fn is_invisible_control(ch: char) -> bool {
    let cp = ch as u32;
    matches!(
        cp,
        0x0000..=0x0008
            | 0x000B..=0x001F
            | 0x007F..=0x009F
            | 0x00AD
            | 0x034F
            | 0x200B
            | 0x200C
            | 0x200E..=0x200F
            | 0x202A..=0x202E
            | 0x2060..=0x2069
            | 0xFEFF
    )
}

/// Remove invisible terminal control characters (Kitty placeholders, C0/C1,
/// zero-width/BiDi format marks) and normalize non-breaking/exotic spaces.
pub fn sanitize_terminal_text(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut skip_kitty_diacritics = false;
    for ch in input.chars() {
        if ch == '\u{10EEEE}' {
            skip_kitty_diacritics = true;
            continue;
        }
        if skip_kitty_diacritics {
            if is_combining_mark(ch) {
                continue;
            }
            skip_kitty_diacritics = false;
        }
        if is_exotic_space(ch) {
            out.push(' ');
        } else if is_invisible_control(ch) {
            continue;
        } else {
            out.push(ch);
        }
    }
    out
}

pub(crate) fn is_cjk_or_fullwidth(ch: char) -> bool {
    let cp = ch as u32;
    matches!(
        cp,
        0x2E80..=0x2FFF
            | 0x3000..=0x303F
            | 0x3040..=0x30FF
            | 0x31C0..=0x31EF
            | 0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xF900..=0xFAFF
            | 0xFE10..=0xFE6F
            | 0xFF00..=0xFFEF
    )
}

pub(crate) fn is_url_or_path_continuation_char(ch: char) -> bool {
    matches!(
        ch,
        '/' | '\\' | '?' | '&' | '=' | '-' | '_' | '.' | ':' | '#' | '%' | '~' | '@'
    )
}

pub(crate) fn is_border_char(ch: char) -> bool {
    matches!(ch, '│' | '┃' | '║')
}

pub(crate) fn leading_spaces(s: &str) -> usize {
    s.chars().take_while(|ch| *ch == ' ').count()
}

/// Strips a leading AI Agent / shell input prompt prefix (e.g. `> `, `❯ `, `› `, `» `)
/// after optional leading spaces. Returns `None` if the line does not start with one.
pub(crate) fn strip_input_prompt_prefix(line: &str) -> Option<&str> {
    let lead = leading_spaces(line);
    let rest = &line[lead..];
    for prefix in ["> ", "❯ ", "› ", "» "] {
        if let Some(after) = rest.strip_prefix(prefix) {
            return Some(after);
        }
    }
    None
}
