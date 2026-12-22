use crate::sanitize::{
    is_border_char, is_cjk_or_fullwidth, is_url_or_path_continuation_char, leading_spaces,
    sanitize_terminal_text, strip_input_prompt_prefix,
};
use crate::TerminalSnapshot;

/// Controls how multi-row terminal selections are joined when copied.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CopyMode {
    /// Strips invisible control characters, removes common TUI vertical border
    /// prefixes, and joins consecutive prose lines into a continuous paragraph
    /// while preserving blank lines, lists, headings, shell prompts, diffs, and code blocks.
    Smart,
    /// Strips invisible control characters while preserving exact physical line
    /// breaks (except explicit terminal `wrapped_rows`) and indentation.
    Raw,
}

/// Classification of a long-press location relative to an active AI Agent / shell input area.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum InputAreaHit {
    Outside,
    EmptyInput,
    NonEmptyInput,
}

fn is_standalone_block_line(line: &str) -> bool {
    let trimmed = line.trim();
    trimmed.starts_with('#')
        || trimmed.starts_with("```")
        || trimmed
            .chars()
            .next()
            .is_some_and(|c| matches!(c, '─' | '═' | '┌' | '├' | '└' | '╭' | '╰'))
}

fn detect_common_border_prefix(rows: &[&str]) -> Option<usize> {
    let non_empty: Vec<&str> = rows.iter().copied().filter(|r| !r.is_empty()).collect();
    if non_empty.len() < 2 {
        return None;
    }
    let first = non_empty[0];
    let first_lead = leading_spaces(first);
    let after_lead = &first[first_lead..];
    let border_ch = after_lead.chars().next()?;
    if !is_border_char(border_ch) {
        return None;
    }
    let mut prefix_len = first_lead + border_ch.len_utf8();
    if first[prefix_len..].starts_with(' ') {
        prefix_len += 1;
    }
    let prefix = &first[..prefix_len];
    if non_empty.iter().all(|r| r.starts_with(prefix)) {
        Some(prefix_len)
    } else {
        None
    }
}

fn starts_new_block(line: &str) -> bool {
    let trimmed = line.trim_start();
    if trimmed.is_empty() {
        return true;
    }
    if trimmed.starts_with("```")
        || trimmed.starts_with('#')
        || trimmed.starts_with("@@")
        || trimmed.starts_with("- ")
        || trimmed.starts_with("* ")
        || trimmed.starts_with("• ")
        || trimmed.starts_with("· ")
        || trimmed.starts_with("[ ] ")
        || trimmed.starts_with("[x] ")
        || trimmed.starts_with("[X] ")
        || trimmed.starts_with("$ ")
        || trimmed.starts_with("> ")
        || trimmed.starts_with("❯ ")
        || trimmed.starts_with("% ")
        || trimmed.starts_with("PS ")
        || trimmed.starts_with('|')
    {
        return true;
    }
    if let Some(first) = trimmed.chars().next() {
        if matches!(first, '─' | '═' | '┌' | '├' | '└' | '╭' | '╰') {
            return true;
        }
        if matches!(first, '+' | '-') && trimmed.len() > 1 {
            return true;
        }
    }
    // Numbered list: `1. `, `12) `
    let digits = trimmed.chars().take_while(|c| c.is_ascii_digit()).count();
    if digits > 0 {
        let rest = &trimmed[digits..];
        if rest.starts_with(". ") || rest.starts_with(") ") {
            return true;
        }
    }
    false
}

fn trailing_token_looks_like_link(s: &str) -> bool {
    let token = s.split_whitespace().last().unwrap_or("");
    token.contains("://")
        || token.starts_with("git@")
        || token.starts_with('/')
        || token.starts_with("./")
        || token.starts_with("../")
        || token.starts_with("~/")
        || (token.len() >= 3
            && token.as_bytes()[0].is_ascii_alphabetic()
            && token.as_bytes()[1] == b':'
            && (token.as_bytes()[2] == b'\\' || token.as_bytes()[2] == b'/'))
}

fn is_link_candidate(token: &str) -> bool {
    let lower = token.to_ascii_lowercase();
    if lower.starts_with("https://")
        || lower.starts_with("http://")
        || lower.starts_with("ssh://")
        || lower.starts_with("file://")
        || lower.starts_with("ftp://")
        || lower.starts_with("git@")
    {
        return token.len() > 8;
    }
    if token.len() >= 4
        && token.as_bytes()[0].is_ascii_alphabetic()
        && token.as_bytes()[1] == b':'
        && (token.as_bytes()[2] == b'\\' || token.as_bytes()[2] == b'/')
    {
        return true;
    }
    if token.starts_with("~/")
        || token.starts_with("./")
        || token.starts_with("../")
        || (token.starts_with('/') && token.len() >= 4 && token[1..].contains('/'))
    {
        return true;
    }
    if token.contains('/') && !token.starts_with('/') {
        let last = token.rsplit('/').next().unwrap_or("");
        if let Some(dot) = last.rfind('.') {
            return dot > 0 && dot + 1 < last.len() && last.len() - dot <= 8;
        }
    }
    false
}

fn is_trim_leading_link_char(ch: char) -> bool {
    matches!(ch, '"' | '\'' | '(' | '[' | '{' | '<' | '`' | '“' | '‘' | '（' | '【' | '《')
}

fn is_trim_trailing_link_char(ch: char) -> bool {
    matches!(
        ch,
        '.' | ','
            | ';'
            | ':'
            | '!'
            | '?'
            | ')'
            | ']'
            | '}'
            | '"'
            | '\''
            | '>'
            | '`'
            | '。'
            | '，'
            | '；'
            | '：'
            | '！'
            | '？'
            | '”'
            | '’'
            | '）'
            | '】'
            | '》'
    )
}

struct ExtractedRow {
    text: String,
    right_col: usize,
    wrapped: bool,
}

impl TerminalSnapshot {
    fn extract_row_slice(
        &self,
        row: usize,
        first_column: usize,
        last_column: usize,
    ) -> ExtractedRow {
        let mut row_text = String::new();
        let mut last_cell_start = None;
        let mut right_col = 0usize;
        for column in first_column..=last_column {
            let cell = self.cells.iter().find(|cell| {
                cell.row == row
                    && column >= cell.column
                    && column < cell.column.saturating_add(cell.width.max(1))
            });
            match cell {
                Some(cell) if last_cell_start != Some(cell.column) => {
                    let clean = sanitize_terminal_text(&cell.text);
                    if !clean.is_empty() {
                        if !clean.chars().all(|c| c == ' ') {
                            right_col = cell.column.saturating_add(cell.width.max(1));
                        }
                        row_text.push_str(&clean);
                    }
                    last_cell_start = Some(cell.column);
                }
                Some(_) => {}
                None => {
                    row_text.push(' ');
                    last_cell_start = None;
                }
            }
        }
        ExtractedRow {
            text: row_text.trim_end().to_string(),
            right_col,
            wrapped: self.wrapped_rows.get(row).copied().unwrap_or(false),
        }
    }

    fn cell_char_at(&self, row: usize, column: usize) -> Option<(String, usize)> {
        let cell = self.cells.iter().find(|cell| {
            cell.row == row
                && column >= cell.column
                && column < cell.column.saturating_add(cell.width.max(1))
        })?;
        let clean = sanitize_terminal_text(&cell.text);
        if clean.is_empty() || clean.chars().all(char::is_whitespace) {
            None
        } else {
            Some((clean, cell.width.max(1)))
        }
    }

    /// Return terminal text for an inclusive, row-major cell selection using
    /// smart unwrapping and control-character sanitization.
    pub fn selected_text(
        &self,
        start_row: usize,
        start_column: usize,
        end_row: usize,
        end_column: usize,
    ) -> String {
        self.selected_text_with_mode(
            start_row,
            start_column,
            end_row,
            end_column,
            CopyMode::Smart,
        )
    }

    /// Return terminal text for an inclusive, row-major cell selection with
    /// explicit copy mode (`Smart` or `Raw`).
    pub fn selected_text_with_mode(
        &self,
        start_row: usize,
        start_column: usize,
        end_row: usize,
        end_column: usize,
        mode: CopyMode,
    ) -> String {
        if self.rows == 0 || self.columns == 0 {
            return String::new();
        }
        let start = (
            start_row.min(self.rows - 1),
            start_column.min(self.columns - 1),
        );
        let end = (end_row.min(self.rows - 1), end_column.min(self.columns - 1));
        let (start, end) = if start <= end {
            (start, end)
        } else {
            (end, start)
        };

        let mut rows = Vec::with_capacity(end.0 - start.0 + 1);
        for row in start.0..=end.0 {
            let first_column = if row == start.0 { start.1 } else { 0 };
            let last_column = if row == end.0 {
                end.1
            } else {
                self.columns - 1
            };
            rows.push(self.extract_row_slice(row, first_column, last_column));
        }

        if mode == CopyMode::Raw {
            let mut result = String::new();
            for (idx, r) in rows.iter().enumerate() {
                result.push_str(&r.text);
                if idx + 1 < rows.len() && !r.wrapped {
                    result.push('\n');
                }
            }
            return result;
        }

        // Smart mode: optionally strip a shared TUI left box border prefix.
        let strip_prefix = {
            let raw_refs: Vec<&str> = rows.iter().map(|r| r.text.as_str()).collect();
            if start.1 == 0 {
                detect_common_border_prefix(&raw_refs).unwrap_or(0)
            } else {
                0
            }
        };

        // On real phone/desktop terminals (>= 24 cols), join consecutive non-empty
        // prose lines into one continuous paragraph unless separated by a structural
        // boundary (blank line, list, heading, prompt, diff, fence, box line, indent).
        let continuous_paragraph_mode = self.columns >= 24;
        let narrow_threshold = self.columns.saturating_sub(1);

        let mut result = String::new();
        for idx in 0..rows.len() {
            let curr = &rows[idx];
            let curr_base = if strip_prefix > 0 && curr.text.len() >= strip_prefix {
                &curr.text[strip_prefix..]
            } else {
                curr.text.as_str()
            };
            let curr_text = if idx == 0 && rows.len() > 1 {
                strip_input_prompt_prefix(curr_base).unwrap_or(curr_base)
            } else {
                curr_base
            };
            if idx == 0 {
                result.push_str(curr_text);
            } else {
                let prev = &rows[idx - 1];
                let prev_base = if strip_prefix > 0 && prev.text.len() >= strip_prefix {
                    &prev.text[strip_prefix..]
                } else {
                    prev.text.as_str()
                };
                let prev_text = if idx == 1 {
                    strip_input_prompt_prefix(prev_base).unwrap_or(prev_base)
                } else {
                    prev_base
                };
                let should_join = if prev.wrapped {
                    true
                } else if prev_text.is_empty() || curr_text.is_empty() {
                    false
                } else if !continuous_paragraph_mode && prev.right_col < narrow_threshold {
                    false
                } else if starts_new_block(curr_text) || is_standalone_block_line(prev_text) {
                    false
                } else {
                    let prev_indent = leading_spaces(prev_text);
                    let curr_indent = leading_spaces(curr_text);
                    curr_indent < prev_indent + 2
                };

                if !should_join {
                    result.push('\n');
                    result.push_str(curr_text);
                } else if prev.wrapped {
                    result.push_str(curr_text);
                } else {
                    let curr_trimmed = curr_text.trim_start();
                    let last_ch = prev_text.chars().last();
                    let first_ch = curr_trimmed.chars().next();
                    let no_space = match (last_ch, first_ch) {
                        (Some(a), Some(b)) if is_cjk_or_fullwidth(a) && is_cjk_or_fullwidth(b) => {
                            true
                        }
                        (Some(a), _) if is_url_or_path_continuation_char(a) => true,
                        _ => trailing_token_looks_like_link(prev_text),
                    };
                    if !no_space && !curr_trimmed.is_empty() {
                        result.push(' ');
                    }
                    result.push_str(curr_trimmed);
                }
            }
        }
        result
    }

    /// Expand a touched cell to a whitespace-delimited word on that row.
    pub fn word_bounds(&self, row: usize, column: usize) -> (usize, usize) {
        if self.rows == 0 || self.columns == 0 {
            return (0, 0);
        }
        let row = row.min(self.rows - 1);
        let column = column.min(self.columns - 1);
        let occupied = |candidate: usize| self.cell_char_at(row, candidate).is_some();
        if !occupied(column) {
            return (column, column);
        }
        let mut start = column;
        while start > 0 && occupied(start - 1) {
            start -= 1;
        }
        let mut end = column;
        while end + 1 < self.columns && occupied(end + 1) {
            end += 1;
        }
        (start, end)
    }

    /// Detect a URL or file path at `(row, column)`, following soft-wrapped or
    /// near-edge continuations across adjacent physical rows.
    /// Returns `(start_row, start_col, end_row, end_col, link_text)`.
    pub fn detect_link_at(
        &self,
        row: usize,
        column: usize,
    ) -> Option<(usize, usize, usize, usize, String)> {
        if self.rows == 0 || self.columns == 0 {
            return None;
        }
        let row = row.min(self.rows - 1);
        let column = column.min(self.columns - 1);
        if self.cell_char_at(row, column).is_none() {
            return None;
        }

        let (mut start_col, mut end_col) = self.word_bounds(row, column);
        let mut start_row = row;
        let mut end_row = row;
        let wrap_threshold = self.columns.saturating_sub(5);

        // Extend upward when token starts at col 0 and previous row likely wrapped.
        while start_col == 0 && start_row > 0 {
            let prev_row = start_row - 1;
            let prev_wrapped = self.wrapped_rows.get(prev_row).copied().unwrap_or(false);
            let prev_extract = self.extract_row_slice(prev_row, 0, self.columns - 1);
            if prev_extract.text.is_empty()
                || (!prev_wrapped && prev_extract.right_col < wrap_threshold)
            {
                break;
            }
            let last_col = prev_extract.right_col.saturating_sub(1);
            if self.cell_char_at(prev_row, last_col).is_none() {
                break;
            }
            let (ps, _) = self.word_bounds(prev_row, last_col);
            start_row = prev_row;
            start_col = ps;
        }

        // Extend downward when token reaches near right edge or row is wrapped.
        while end_row + 1 < self.rows {
            let curr_wrapped = self.wrapped_rows.get(end_row).copied().unwrap_or(false);
            let curr_extract = self.extract_row_slice(end_row, 0, self.columns - 1);
            let reaches_end = end_col + 1 >= curr_extract.right_col
                && (curr_wrapped || curr_extract.right_col >= wrap_threshold);
            if !reaches_end {
                break;
            }
            let next_row = end_row + 1;
            if self.cell_char_at(next_row, 0).is_none() {
                break;
            }
            let (_, ne) = self.word_bounds(next_row, 0);
            end_row = next_row;
            end_col = ne;
        }

        let mut text = String::new();
        for r in start_row..=end_row {
            let c0 = if r == start_row { start_col } else { 0 };
            let c1 = if r == end_row {
                end_col
            } else {
                self.columns - 1
            };
            text.push_str(&self.extract_row_slice(r, c0, c1).text);
        }

        // Trim surrounding quotes/brackets and trailing punctuation while adjusting bounds.
        let mut chars: Vec<char> = text.chars().collect();
        while let Some(&first) = chars.first() {
            if is_trim_leading_link_char(first) {
                chars.remove(0);
                if start_col + 1 < self.columns {
                    start_col += 1;
                } else if start_row < end_row {
                    start_row += 1;
                    start_col = 0;
                }
            } else {
                break;
            }
        }
        while let Some(&last) = chars.last() {
            if is_trim_trailing_link_char(last) {
                chars.pop();
                if end_col > 0 {
                    end_col -= 1;
                } else if end_row > start_row {
                    end_row -= 1;
                    end_col = self.columns.saturating_sub(1);
                }
            } else {
                break;
            }
        }

        let candidate: String = chars.into_iter().collect();
        if is_link_candidate(&candidate) {
            Some((start_row, start_col, end_row, end_col, candidate))
        } else {
            None
        }
    }

    /// Classifies whether `(row, column)` is inside an AI Agent / shell input box
    /// near the live cursor, and whether that input cell is currently empty.
    pub fn classify_input_area(&self, row: usize, column: usize) -> InputAreaHit {
        if self.rows == 0 || self.columns == 0 {
            return InputAreaHit::Outside;
        }
        let row = row.min(self.rows - 1);
        let column = column.min(self.columns - 1);
        if row.abs_diff(self.cursor_row) > 2 {
            return InputAreaHit::Outside;
        }

        let scan_start = row.saturating_sub(2);
        let scan_end = row;
        let has_prompt_cue = (scan_start..=scan_end).any(|r| {
            let text = self.extract_row_slice(r, 0, self.columns - 1).text;
            let trimmed = text.trim_start();
            strip_input_prompt_prefix(&text).is_some()
                || trimmed.starts_with("$ ")
                || trimmed.starts_with("PS ")
                || matches!(trimmed.chars().next(), Some('>' | '❯' | '›' | '»'))
        });
        let has_box_border = (row.saturating_sub(2)..=(row + 2).min(self.rows - 1)).any(|r| {
            let text = self.extract_row_slice(r, 0, self.columns - 1).text;
            text.chars()
                .filter(|c| matches!(c, '─' | '═' | '╭' | '╰'))
                .count()
                >= 6
        });
        if !has_prompt_cue && !has_box_border {
            return InputAreaHit::Outside;
        }

        if self.cell_char_at(row, column).is_none() {
            InputAreaHit::EmptyInput
        } else {
            let row_text = self.extract_row_slice(row, 0, self.columns - 1).text;
            if let Some(after) = strip_input_prompt_prefix(&row_text) {
                if after.trim().is_empty() {
                    return InputAreaHit::EmptyInput;
                }
            }
            InputAreaHit::NonEmptyInput
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{CellSnapshot, CellStyleSnapshot, TerminalSnapshot};

    fn blank_style() -> CellStyleSnapshot {
        CellStyleSnapshot {
            foreground_rgba: [255, 255, 255, 255],
            background_rgba: [0, 0, 0, 255],
            intensity: 0,
            italic: false,
            underline: 0,
            strikethrough: false,
            invisible: false,
        }
    }

    fn make_snapshot(columns: usize, lines: &[(&str, bool)]) -> TerminalSnapshot {
        let mut cells = Vec::new();
        let mut wrapped_rows = Vec::new();
        for (row, (text, wrapped)) in lines.iter().enumerate() {
            let mut col = 0;
            for ch in text.chars() {
                let width = if is_cjk_or_fullwidth(ch) { 2 } else { 1 };
                cells.push(CellSnapshot {
                    row,
                    column: col,
                    width,
                    text: ch.to_string(),
                    style: blank_style(),
                    images: Vec::new(),
                });
                col += width;
            }
            wrapped_rows.push(*wrapped);
        }
        TerminalSnapshot {
            columns,
            rows: lines.len(),
            cursor_column: 0,
            cursor_row: 0,
            cells,
            viewport_offset: 0,
            max_viewport_offset: 0,
            viewport_top: 0,
            wrapped_rows,
        }
    }

    #[test]
    fn sanitizes_kitty_placeholders_and_invisible_controls() {
        let dirty = "hello\u{10EEEE}\u{0305}\u{200B}\u{FEFF}\u{0007}\u{00A0}world\u{202E}!";
        assert_eq!(sanitize_terminal_text(dirty), "hello world!");
    }

    #[test]
    fn smart_copy_joins_cjk_and_english_tui_soft_wraps() {
        let cjk = make_snapshot(
            16,
            &[
                ("你好世界欢迎使用", false),
                ("移动端终端客户端", false),
            ],
        );
        // Right col is 16 >= columns(16) - 1, so heuristically joined without space.
        assert_eq!(
            cjk.selected_text_with_mode(0, 0, 1, 15, CopyMode::Smart),
            "你好世界欢迎使用移动端终端客户端"
        );
        assert_eq!(
            cjk.selected_text_with_mode(0, 0, 1, 15, CopyMode::Raw),
            "你好世界欢迎使用\n移动端终端客户端"
        );

        let en = make_snapshot(
            20,
            &[
                ("This is a long line", false),
                ("wrapped by the TUI.", false),
                ("- list item stays", false),
            ],
        );
        assert_eq!(
            en.selected_text_with_mode(0, 0, 2, 19, CopyMode::Smart),
            "This is a long line wrapped by the TUI.\n- list item stays"
        );
    }

    #[test]
    fn smart_copy_strips_common_tui_border_prefix() {
        let snap = make_snapshot(
            20,
            &[
                ("│ first line of text", false),
                ("│ second line here.", false),
            ],
        );
        assert_eq!(
            snap.selected_text_with_mode(0, 0, 1, 19, CopyMode::Smart),
            "first line of text second line here."
        );
    }

    #[test]
    fn detects_cross_line_url_and_windows_path() {
        let url_snap = make_snapshot(
            20,
            &[
                ("https://example.com/", false),
                ("very/long/path/to/", false),
                ("file.txt).", false),
            ],
        );
        let found = url_snap.detect_link_at(1, 5).expect("expected URL");
        assert_eq!(found.0, 0);
        assert_eq!(found.1, 0);
        assert_eq!(found.2, 2);
        assert_eq!(found.4, "https://example.com/very/long/path/to/file.txt");

        let path_snap = make_snapshot(
            20,
            &[
                ("C:\\Users\\Admin\\code\\", false),
                ("wezterm\\main.rs", false),
            ],
        );
        let found_path = path_snap.detect_link_at(0, 3).expect("expected Windows path");
        assert_eq!(found_path.4, "C:\\Users\\Admin\\code\\wezterm\\main.rs");
    }

    #[test]
    fn smart_copy_joins_early_wrapped_portrait_paragraph() {
        let snap = make_snapshot(
            42,
            &[
                ("这是一个手机竖屏上的测试段落", false),
                ("每行都远没写满屏幕右边", false),
                ("但复制下来应该是一整段", false),
                ("", false),
                ("第二段开头。", false),
            ],
        );
        assert_eq!(
            snap.selected_text_with_mode(0, 0, 4, 41, CopyMode::Smart),
            "这是一个手机竖屏上的测试段落每行都远没写满屏幕右边但复制下来应该是一整段\n\n第二段开头。"
        );
    }

    #[test]
    fn classifies_ai_agent_input_area() {
        let mut snap = make_snapshot(
            40,
            &[
                ("────────────────────────────────", false),
                ("❯ ", false),
                ("────────────────────────────────", false),
            ],
        );
        snap.cursor_row = 1;
        assert_eq!(snap.classify_input_area(1, 5), InputAreaHit::EmptyInput);
        assert_eq!(snap.classify_input_area(0, 2), InputAreaHit::NonEmptyInput);

        let mut typed = make_snapshot(
            40,
            &[
                ("normal output line", false),
                ("other line", false),
                ("more output", false),
                ("❯ hello world", false),
            ],
        );
        typed.cursor_row = 3;
        assert_eq!(typed.classify_input_area(3, 5), InputAreaHit::NonEmptyInput);
        assert_eq!(typed.classify_input_area(0, 5), InputAreaHit::Outside);
    }
}
