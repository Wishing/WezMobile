//! AI Agent / shell input-box detection and exact content bounds extraction.

use crate::sanitize::strip_input_prompt_prefix;
use crate::TerminalSnapshot;

/// Classification of a long-press location relative to an active AI Agent / shell input box.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum InputAreaHit {
    Outside,
    EmptyInput,
    NonEmptyInput {
        start_row: usize,
        start_col: usize,
        end_row: usize,
        end_col: usize,
    },
}

fn is_horizontal_border_row(text: &str) -> bool {
    text.chars()
        .filter(|c| matches!(c, '─' | '═' | '╭' | '╰'))
        .count()
        >= 6
}

fn prompt_prefix_cols(text: &str) -> Option<usize> {
    let lead = text.chars().take_while(|c| *c == ' ').count();
    let rest = &text[lead..];
    for prefix in ["> ", "❯ ", "› ", "» ", "$ ", "PS "] {
        if rest.starts_with(prefix) {
            return Some(lead + prefix.chars().count());
        }
    }
    if matches!(rest.chars().next(), Some('>' | '❯' | '›' | '»')) {
        return Some(lead + 1);
    }
    let _ = strip_input_prompt_prefix(text);
    None
}

impl TerminalSnapshot {
    /// Detects whether `(row, column)` lies inside an AI Agent / shell input box
    /// near the live cursor (scanning up to 8 rows for enclosing borders or prompt),
    /// and returns exact content bounds excluding the prompt prefix and borders.
    pub fn detect_input_box(&self, row: usize, _column: usize) -> InputAreaHit {
        if self.rows == 0 || self.columns == 0 {
            return InputAreaHit::Outside;
        }
        let row = row.min(self.rows - 1);
        let cursor_row = self.cursor_row.min(self.rows - 1);
        let max_scan = 8usize;

        let row_text = |r: usize| self.extract_row_slice(r, 0, self.columns - 1).text;

        // Locate enclosing horizontal border above cursor (if any).
        let top_border = (cursor_row.saturating_sub(max_scan)..cursor_row)
            .rev()
            .find(|&r| is_horizontal_border_row(&row_text(r)));
        let bottom_border = (cursor_row + 1..=(cursor_row + max_scan).min(self.rows - 1))
            .find(|&r| is_horizontal_border_row(&row_text(r)));

        let (box_top, box_bottom, has_cue) = if let (Some(tb), Some(bb)) = (top_border, bottom_border) {
            if tb + 1 < bb {
                (tb + 1, bb - 1, true)
            } else {
                return InputAreaHit::Outside;
            }
        } else {
            // Fall back to prompt-anchored input block ending at or slightly below cursor.
            let prompt_row = (cursor_row.saturating_sub(max_scan)..=cursor_row)
                .rev()
                .find(|&r| prompt_prefix_cols(&row_text(r)).is_some());
            match prompt_row {
                Some(pr) => (pr, cursor_row, true),
                None => (cursor_row, cursor_row, false),
            }
        };

        if !has_cue || row < box_top || row > box_bottom {
            return InputAreaHit::Outside;
        }

        // Compute content bounds inside [box_top..=box_bottom], skipping prompt prefix
        // on the first content row and ignoring trailing whitespace.
        let mut first_pos: Option<(usize, usize)> = None;
        let mut last_pos: Option<(usize, usize)> = None;
        for r in box_top..=box_bottom {
            let extracted = self.extract_row_slice(r, 0, self.columns - 1);
            if is_horizontal_border_row(&extracted.text) {
                continue;
            }
            let min_col = if r == box_top {
                prompt_prefix_cols(&extracted.text).unwrap_or(0)
            } else {
                0
            };
            let mut row_first: Option<usize> = None;
            let mut row_last: Option<usize> = None;
            for c in min_col..self.columns {
                if self.cell_char_at(r, c).is_some() {
                    if row_first.is_none() {
                        row_first = Some(c);
                    }
                    row_last = Some(c);
                }
            }
            if let (Some(rf), Some(rl)) = (row_first, row_last) {
                if first_pos.is_none() {
                    first_pos = Some((r, rf));
                }
                last_pos = Some((r, rl));
            }
        }

        match (first_pos, last_pos) {
            (Some((sr, sc)), Some((er, ec))) => InputAreaHit::NonEmptyInput {
                start_row: sr,
                start_col: sc,
                end_row: er,
                end_col: ec,
            },
            _ => InputAreaHit::EmptyInput,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{CellSnapshot, CellStyleSnapshot, TerminalSnapshot};

    fn make_snap(columns: usize, cursor_row: usize, lines: &[&str]) -> TerminalSnapshot {
        let style = CellStyleSnapshot {
            foreground_rgba: [255, 255, 255, 255],
            background_rgba: [0, 0, 0, 255],
            intensity: 0,
            italic: false,
            underline: 0,
            strikethrough: false,
            invisible: false,
        };
        let mut cells = Vec::new();
        let mut wrapped_rows = Vec::new();
        for (row, text) in lines.iter().enumerate() {
            for (col, ch) in text.chars().enumerate() {
                cells.push(CellSnapshot {
                    row,
                    column: col,
                    width: 1,
                    text: ch.to_string(),
                    style,
                    images: Vec::new(),
                });
            }
            wrapped_rows.push(false);
        }
        TerminalSnapshot {
            columns,
            rows: lines.len(),
            cursor_column: 0,
            cursor_row,
            cells,
            viewport_offset: 0,
            max_viewport_offset: 0,
            viewport_top: 0,
            wrapped_rows,
        }
    }

    #[test]
    fn detects_empty_bordered_input_box() {
        let snap = make_snap(
            40,
            1,
            &[
                "────────────────────────────────",
                "❯ ",
                "────────────────────────────────",
            ],
        );
        assert_eq!(snap.detect_input_box(1, 5), InputAreaHit::EmptyInput);
    }

    #[test]
    fn detects_multiline_non_empty_input_box_excluding_prompt() {
        let snap = make_snap(
            40,
            5,
            &[
                "normal output above",
                "────────────────────────────────",
                "❯ first line of prompt",
                "second line",
                "third line",
                "fourth line",
                "────────────────────────────────",
            ],
        );
        assert_eq!(snap.detect_input_box(0, 3), InputAreaHit::Outside);
        let hit = snap.detect_input_box(2, 5);
        assert_eq!(
            hit,
            InputAreaHit::NonEmptyInput {
                start_row: 2,
                start_col: 2,
                end_row: 5,
                end_col: 10,
            }
        );
    }
}
