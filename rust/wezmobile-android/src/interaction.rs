use crate::*;

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub(crate) struct CellPoint {
    pub(crate) row: usize,
    pub(crate) column: usize,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct CellSelection {
    pub(crate) anchor_start: CellPoint,
    pub(crate) anchor_end: CellPoint,
    pub(crate) focus: CellPoint,
}

impl CellSelection {
    pub(crate) fn range(self) -> (CellPoint, CellPoint) {
        if self.focus < self.anchor_start {
            (self.focus, self.anchor_end)
        } else if self.focus > self.anchor_end {
            (self.anchor_start, self.focus)
        } else {
            (self.anchor_start, self.anchor_end)
        }
    }

    pub(crate) fn contains(self, point: CellPoint) -> bool {
        let (start, end) = self.range();
        point >= start && point <= end
    }

    /// Updates either the start or end handle of the active selection.
    /// Returns `true` when dragging caused start and end to cross (flip).
    pub(crate) fn update_handle(&mut self, is_start: bool, point: CellPoint) -> bool {
        let (mut start, mut end) = self.range();
        let mut flipped = false;
        if is_start {
            start = point;
            if start > end {
                std::mem::swap(&mut start, &mut end);
                flipped = true;
            }
        } else {
            end = point;
            if end < start {
                std::mem::swap(&mut start, &mut end);
                flipped = true;
            }
        }
        self.anchor_start = start;
        self.anchor_end = end;
        self.focus = end;
        flipped
    }

    /// Shifts selection rows when the viewport scrolls during edge auto-scroll.
    pub(crate) fn shift_rows(&mut self, delta: isize, max_row: usize) {
        let shift = |p: CellPoint| CellPoint {
            row: (p.row as isize)
                .saturating_add(delta)
                .clamp(0, max_row as isize) as usize,
            column: p.column,
        };
        self.anchor_start = shift(self.anchor_start);
        self.anchor_end = shift(self.anchor_end);
        self.focus = shift(self.focus);
    }
}

#[derive(Debug)]
pub(crate) struct ViewInteraction {
    pub(crate) viewport_offset: usize,
    pub(crate) max_viewport_offset: usize,
    /// Absolute physical row anchoring the viewport while browsing history.
    /// `None` follows the live bottom.
    pub(crate) pinned_top: Option<isize>,
    pub(crate) selection: Option<CellSelection>,
}

impl ViewInteraction {
    pub(crate) const fn new() -> Self {
        Self {
            viewport_offset: 0,
            max_viewport_offset: 0,
            pinned_top: None,
            selection: None,
        }
    }

    pub(crate) fn observe_snapshot(&mut self, snapshot: &TerminalSnapshot) {
        self.viewport_offset = snapshot.viewport_offset;
        self.max_viewport_offset = snapshot.max_viewport_offset;
        self.pinned_top = if snapshot.viewport_offset > 0 {
            Some(snapshot.viewport_top)
        } else {
            None
        };
    }

    pub(crate) fn reset(&mut self) {
        self.viewport_offset = 0;
        self.max_viewport_offset = 0;
        self.pinned_top = None;
        self.selection = None;
    }
}

