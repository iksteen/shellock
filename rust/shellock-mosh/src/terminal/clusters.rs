//! Characters that another terminal may draw wider or narrower than mosh does.
//!
//! mosh gives every character the width that `wcwidth` has for it, and lets the characters that
//! modify it take no room. Terminals that know about emoji join some characters, and give the
//! result another width: a flag, an emoji with a skin tone, or `⚠` with a variation selector.
//! Text painted right after one of those would end up in the wrong column. On the last row that
//! even scrolls the whole screen, when the last character no longer fits.

use crate::attrs::Attrs;
use crate::links::{Hyperlink, Links};
use crate::term::{BufWrite as _, ClearAttrs, MoveTo};

const JOINER: char = '\u{200d}';
const EMOJI_PRESENTATION: char = '\u{fe0f}';

/// Cells of one row that are painted by themselves.
#[derive(Debug, Eq, PartialEq)]
struct Cluster {
    row: u16,
    column: u16,
    width: u16,
    /// How many columns a terminal needs at most.
    widest: u16,
    text: String,
    attrs: Attrs,
    /// What follows in those columns, with its column.
    next: Vec<(u16, String, Attrs)>,
}

/// A screen with spaces in place of its clusters, which go on top.
pub(super) struct Layers {
    pub(super) text: vt100::Screen,
    clusters: Vec<Cluster>,
}

impl Layers {
    /// None if every terminal draws this screen the same way.
    pub(super) fn of(screen: &vt100::Screen) -> Option<Self> {
        if find(screen).is_empty() {
            return None;
        }
        let mut text = screen.clone();
        make_room_for_emoji(&mut text);
        let clusters = find(&text);
        for cluster in &clusters {
            text.fill(cluster.row, cluster.column, cluster.width, ' ');
        }
        let (row, _) = text.cursor_position();
        let (_, columns) = screen.size();
        if clusters
            .iter()
            .any(|cluster| cluster.row == row && cluster.column + cluster.width >= columns)
        {
            // The cursor only gets behind the last column by painting the character there again,
            // which would replace the cluster.
            text.keep_cursor_in_row();
        }
        Some(Self { text, clusters })
    }

    /// All clusters, for a terminal that shows `text`.
    pub(super) fn paint(&self) -> Vec<u8> {
        self.paint_if(|_| true)
    }

    fn paint_if(&self, wanted: impl Fn(&Cluster) -> bool) -> Vec<u8> {
        let mut output = Vec::new();
        let (_, columns) = self.text.size();
        let links = self.text.links();
        for cluster in self.clusters.iter().filter(|cluster| wanted(cluster)) {
            cluster.paint(columns, links, &mut output);
        }
        if !output.is_empty() {
            Hyperlink("").write_buf(&mut output);
            ClearAttrs.write_buf(&mut output);
            output.extend(self.text.cursor_state_formatted());
            output.extend(self.text.attributes_formatted());
        }
        output
    }
}

/// Turns a terminal that shows `previous` into one that shows `current`, of the same size.
pub(super) fn difference(previous: &vt100::Screen, current: &vt100::Screen) -> Vec<u8> {
    let (before, after) = (Layers::of(previous), Layers::of(current));
    let mut old_text = before
        .as_ref()
        .map_or_else(|| previous.clone(), |layers| layers.text.clone());
    for old in before.iter().flat_map(|layers| &layers.clusters) {
        let remains = after
            .as_ref()
            .is_some_and(|layers| layers.clusters.contains(old));
        if !remains {
            // Differs from whatever is there now, so that it gets painted over.
            old_text.fill(old.row, old.column, old.width, '\0');
        }
    }
    let Some(after) = after else {
        return current.state_diff(&old_text);
    };
    let mut output = after.text.state_diff(&old_text);
    let (rows, columns) = current.size();
    let wraps_differently = |row| previous.row_wrapped(row) != current.row_wrapped(row);
    let changed: Vec<bool> = (0..rows)
        .map(|row| {
            // The text next to a cluster may be in cells that it covers.
            (0..columns).any(|column| previous.cell(row, column) != current.cell(row, column))
                // This paints the last character again, and the first one of the next row.
                || wraps_differently(row)
                || row > 0 && wraps_differently(row - 1)
        })
        .collect();
    output.extend(after.paint_if(|cluster| changed[usize::from(cluster.row)]));
    output
}

impl Cluster {
    fn paint(&self, columns: u16, links: &Links, output: &mut Vec<u8>) {
        // Must not wrap, wherever the terminal thinks that it ends.
        let at_end = self.column + self.widest >= columns;
        if at_end {
            output.extend(b"\x1b[?7l");
        }
        write_at(self.row, self.column, &self.text, self.attrs, links, output);
        if at_end {
            output.extend(b"\x1b[?7h");
        }
        for (column, text, attrs) in &self.next {
            write_at(self.row, *column, text, *attrs, links, output);
        }
    }
}

fn write_at(row: u16, column: u16, text: &str, attrs: Attrs, links: &Links, output: &mut Vec<u8>) {
    // The position is absolute, and also keeps the text from joining what was painted before it.
    MoveTo::new(crate::grid::Pos { row, col: column }).write_buf(output);
    Hyperlink("").write_buf(output);
    ClearAttrs.write_buf(output);
    attrs.write_escape_code_diff(output, &Attrs::default(), links);
    output.extend(text.as_bytes());
}

/// Gives characters such as `⚠` with a variation selector the two columns that they need.
///
/// They have only one in mosh, but most programs that use them count two. The last column of a row
/// is then left over, so what follows can move into the place that the program meant. If the row is
/// full, its program counts as mosh does, and the character is better off without its selector.
fn make_room_for_emoji(screen: &mut vt100::Screen) {
    let (rows, columns) = screen.size();
    for row in 0..rows {
        for column in 0..columns {
            let is_narrow_emoji = screen.cell(row, column).is_some_and(|cell| {
                !cell.is_wide() && cell.contents().contains(EMOJI_PRESENTATION)
            });
            if !is_narrow_emoji {
                continue;
            }
            let has_room = column + 1 < columns
                && !screen.row_wrapped(row)
                && is_blank(screen, row, columns - 1);
            if has_room {
                let (cursor_row, cursor_column) = screen.cursor_position();
                // At the end of the text, the cursor moves along. Elsewhere, a program put it there.
                let follows = cursor_row == row
                    && cursor_column > column
                    && (cursor_column..columns).all(|column| is_blank(screen, row, column));
                screen.insert_blank(row, column + 1);
                if follows {
                    screen.move_cursor_right();
                }
            } else {
                screen.remove_from_cell(row, column, EMOJI_PRESENTATION);
            }
        }
    }
}

fn is_blank(screen: &vt100::Screen, row: u16, column: u16) -> bool {
    screen
        .cell(row, column)
        .is_some_and(|cell| matches!(cell.contents(), "" | " ") && !cell.is_wide_continuation())
}

fn find(screen: &vt100::Screen) -> Vec<Cluster> {
    let (rows, columns) = screen.size();
    let mut clusters = Vec::new();
    for row in 0..rows {
        let mut column = 0;
        while column < columns {
            match cluster_at(screen, row, column) {
                Some(cluster) => {
                    column += cluster.width;
                    clusters.push(cluster);
                }
                None => column += 1,
            }
        }
    }
    clusters
}

fn cluster_at(screen: &vt100::Screen, row: u16, column: u16) -> Option<Cluster> {
    let first = screen.cell(row, column)?;
    if has_certain_width(first.contents()) {
        return None;
    }
    let attrs = *first.attrs();
    let columns_of = |cell: &vt100::Cell| if cell.is_wide() { 2 } else { 1 };
    let following = |width: u16| screen.cell(row, column + width);
    let mut text = first.contents().to_owned();
    let mut width = columns_of(first);
    // A terminal that does not join them may draw each in two columns.
    let mut widest = 2;
    while let Some(cell) = following(width)
        && *cell.attrs() == attrs
        && joins(&text, cell.contents())
    {
        text.push_str(cell.contents());
        width += columns_of(cell);
        widest += 2;
    }
    while width < widest
        && let Some(cell) = following(width)
        && matches!(cell.contents(), "" | " ")
        && *cell.attrs() == attrs
    {
        width += 1;
    }
    let mut next = Vec::new();
    let mut end = width;
    while end < widest
        && let Some(cell) = following(end)
        && has_certain_width(cell.contents())
    {
        let contents = if cell.has_contents() {
            cell.contents()
        } else {
            " "
        };
        next.push((column + end, contents.to_owned(), *cell.attrs()));
        end += columns_of(cell);
    }
    Some(Cluster {
        row,
        column,
        width,
        widest,
        text,
        attrs,
        next,
    })
}

/// Whether terminals draw `next` as a part of the character that `text` is.
fn joins(text: &str, next: &str) -> bool {
    let is_regional = |character: char| ('\u{1f1e6}'..='\u{1f1ff}').contains(&character);
    let mut characters = text.chars();
    let (first, second) = (characters.next(), characters.next());
    next.chars().next().is_some_and(|character| {
        text.ends_with(JOINER) && !character.is_ascii()
            || ('\u{1f3fb}'..='\u{1f3ff}').contains(&character)
            || is_regional(character) && second.is_none() && first.is_some_and(is_regional)
    })
}

/// Whether every terminal gives the text of a cell the width that mosh gives it.
fn has_certain_width(text: &str) -> bool {
    let mut characters = text.chars();
    let Some(first) = characters.next() else {
        return true;
    };
    is_certain(first)
        && characters.all(|mark| {
            // `1` and some others can become emoji, with other marks than these.
            ('\u{300}'..='\u{36f}').contains(&mark)
        })
}

/// Only what is common in terminals. Others also display well, but take more bytes.
fn is_certain(character: char) -> bool {
    matches!(
        character,
        ' '..='~'
            | '\u{a0}'..='\u{2ff}'
            | '\u{370}'..='\u{482}'
            | '\u{48a}'..='\u{52f}'
            | '\u{5d0}'..='\u{5ea}'
            | '\u{620}'..='\u{64a}'
            | '\u{1e00}'..='\u{1fff}'
            | '\u{2010}'..='\u{2027}'
            | '\u{2030}'..='\u{205e}'
            | '\u{2070}'..='\u{209c}'
            | '\u{20a0}'..='\u{20c0}'
            | '\u{2100}'..='\u{25ff}'
            | '\u{2800}'..='\u{28ff}'
            | '\u{3041}'..='\u{3096}'
            | '\u{30a0}'..='\u{30ff}'
            | '\u{3400}'..='\u{4dbf}'
            | '\u{4e00}'..='\u{9fff}'
            | '\u{ac00}'..='\u{d7a3}'
            | '\u{e000}'..='\u{f8ff}'
            | '\u{fffd}'
    )
}

#[cfg(test)]
mod tests {
    use proptest::prelude::*;

    use super::super::{TerminalPainter, TerminalState};
    use super::*;

    /// A terminal that joins characters and gives them other widths, as the one of the app does.
    struct Terminal {
        cells: Vec<Vec<String>>,
        row: usize,
        column: usize,
        wrap_pending: bool,
        wraps: bool,
        /// Where the last character is, if the next one may join it.
        last: Option<(usize, usize)>,
        width_of: fn(&str) -> usize,
        joins: bool,
        scrolled: bool,
        /// As the app's terminal knows them: from where a link starts to where it ends.
        links: Vec<Vec<Option<String>>>,
        link: Option<(String, usize, usize)>,
    }

    /// Stands for the second half of a wide character.
    const COVERED: &str = "<";

    impl Terminal {
        fn new(rows: usize, columns: usize, width_of: fn(&str) -> usize) -> Self {
            Self {
                cells: vec![vec![String::new(); columns]; rows],
                row: 0,
                column: 0,
                wrap_pending: false,
                wraps: true,
                last: None,
                width_of,
                joins: true,
                scrolled: false,
                links: vec![vec![None; columns]; rows],
                link: None,
            }
        }

        /// Where the app's terminal says that the cursor is, for links: behind the last column, if
        /// the next character wraps.
        fn link_column(&self) -> usize {
            if self.wrap_pending {
                self.columns()
            } else {
                self.column
            }
        }

        /// Gives the cells from the start of the link to the cursor its address.
        fn end_link(&mut self) {
            let Some((uri, row, column)) = self.link.take() else {
                return;
            };
            let columns = self.columns();
            let cursor = self.link_column();
            for at in row..=self.row {
                let start = if at == row { column } else { 0 };
                let end = if at == self.row { cursor } else { columns };
                for cell in self.links[at].iter_mut().take(end).skip(start) {
                    *cell = Some(uri.clone());
                }
            }
        }

        fn show(&mut self, output: &[u8]) {
            vte::Parser::new().advance(self, output);
        }

        fn columns(&self) -> usize {
            self.cells[0].len()
        }

        fn line_feed(&mut self) {
            if self.row + 1 == self.cells.len() {
                self.scrolled = true;
                self.cells.remove(0);
                self.cells.push(vec![String::new(); self.columns()]);
                self.links.remove(0);
                self.links.push(vec![None; self.columns()]);
            } else {
                self.row += 1;
            }
        }

        fn erase(&mut self, start: usize, end: usize) {
            for link in self.links[self.row].iter_mut().take(end).skip(start) {
                *link = None;
            }
            let row = &mut self.cells[self.row];
            for column in start..end.min(row.len()) {
                if row[column] == COVERED {
                    row[column - 1] = String::new();
                }
                if row.get(column + 1).is_some_and(|next| next == COVERED) {
                    row[column + 1] = String::new();
                }
                row[column] = String::new();
            }
        }

        fn text(&self, row: usize) -> String {
            self.cells[row]
                .iter()
                .map(|cell| if cell.is_empty() { " " } else { cell })
                .collect::<String>()
                .trim_end()
                .to_owned()
        }
    }

    impl vte::Perform for Terminal {
        fn print(&mut self, character: char) {
            let mut text = character.to_string();
            if let Some((row, column)) = self.last {
                let last = &self.cells[row][column];
                if unicode_width::UnicodeWidthChar::width(character) == Some(0)
                    || self.joins && joins(last, &text)
                {
                    text = format!("{last}{text}");
                    self.erase(column, column + 1);
                    (self.row, self.column, self.wrap_pending) = (row, column, false);
                }
            }
            let mut width = (self.width_of)(&text);
            if self.wrap_pending || self.column + width > self.columns() {
                if self.wraps {
                    self.line_feed();
                    self.column = 0;
                }
                self.wrap_pending = false;
                width = width.min(self.columns() - self.column);
            }
            self.erase(self.column, self.column + width);
            self.cells[self.row][self.column] = text;
            if width == 2 {
                self.cells[self.row][self.column + 1] = COVERED.to_owned();
            }
            self.last = Some((self.row, self.column));
            if self.column + width >= self.columns() {
                self.wrap_pending = self.wraps;
            } else {
                self.column += width;
            }
        }

        fn execute(&mut self, byte: u8) {
            self.last = None;
            match byte {
                b'\r' => (self.column, self.wrap_pending) = (0, false),
                b'\n' => self.line_feed(),
                8 => {
                    self.column = self.column.saturating_sub(1);
                    self.wrap_pending = false;
                }
                _ => panic!("control {byte}"),
            }
        }

        fn esc_dispatch(&mut self, _: &[u8], _: bool, _: u8) {
            self.last = None;
        }

        fn osc_dispatch(&mut self, params: &[&[u8]], _: bool) {
            if let [b"8", _, uri @ ..] = params {
                self.end_link();
                let uri = String::from_utf8(uri.join(&b";"[..])).unwrap();
                if !uri.is_empty() {
                    self.link = Some((uri, self.row, self.link_column()));
                }
            }
        }

        fn csi_dispatch(&mut self, params: &vte::Params, prefix: &[u8], _: bool, action: char) {
            self.last = None;
            let params: Vec<usize> = params.iter().map(|param| usize::from(param[0])).collect();
            let count = |index: usize| params.get(index).copied().unwrap_or(0).max(1);
            match action {
                'H' => {
                    self.row = (count(0) - 1).min(self.cells.len() - 1);
                    self.column = (count(1) - 1).min(self.columns() - 1);
                    self.wrap_pending = false;
                }
                'C' => {
                    self.column = (self.column + count(0)).min(self.columns() - 1);
                    self.wrap_pending = false;
                }
                'X' => self.erase(self.column, self.column + count(0)),
                'K' => self.erase(self.column, self.columns()),
                'J' => {
                    let columns = self.columns();
                    self.cells.fill(vec![String::new(); columns]);
                    self.links.fill(vec![None; columns]);
                }
                'h' | 'l' if prefix == b"?" && params == [7] => self.wraps = action == 'h',
                'h' | 'l' | 'm' => {}
                _ => panic!("sequence {action}"),
            }
        }
    }

    fn is_plain(text: &str) -> bool {
        has_certain_width(text)
    }

    /// Flags, emoji with a selector and so on are wide, everything else is as in mosh.
    fn joined(text: &str) -> usize {
        let first = text.chars().next().unwrap();
        let many = text.chars().count() > 1;
        if !is_plain(text) && many || ('\u{1f1e6}'..='\u{1f1ff}').contains(&first) {
            return 2;
        }
        crate::terminal_width::width(first).unwrap_or(1).max(1)
    }

    fn all_narrow(text: &str) -> usize {
        if is_plain(text) { joined(text) } else { 1 }
    }

    fn all_wide(text: &str) -> usize {
        if is_plain(text) { joined(text) } else { 2 }
    }

    fn assert_shows(terminal: &Terminal, state: &TerminalState) {
        assert!(!terminal.scrolled);
        let layers = Layers::of(state.screen());
        let screen = layers
            .as_ref()
            .map_or(state.screen(), |layers| &layers.text);
        let (rows, columns) = screen.size();
        let clusters = layers
            .as_ref()
            .map_or(&[][..], |layers| &layers.clusters[..]);
        for (row, column) in (0..rows).flat_map(|row| (0..columns).map(move |column| (row, column)))
        {
            let shown = &terminal.cells[usize::from(row)][usize::from(column)];
            let is_in = |cluster: &&Cluster| {
                cluster.row == row
                    && (cluster.column..cluster.column + cluster.width).contains(&column)
            };
            let cell = screen.cell(row, column).unwrap();
            let link = screen.links().uri(cell.attrs().link);
            let shown_link = terminal.links[usize::from(row)][usize::from(column)].as_deref();
            let in_cluster = clusters.iter().any(|cluster| is_in(&cluster));
            // A wide character of a link that does not fit wraps, and the link then also covers
            // the last cell of the row, which it went past.
            let passed = column + 1 == columns && screen.row_wrapped(row);
            if !in_cluster && !cell.is_wide_continuation() && !passed {
                assert_eq!(shown_link, link, "link at {row}, {column}");
            }
            if let Some(cluster) = clusters.iter().find(is_in) {
                // Without room for it, the character after it may win.
                let has_room = cluster.width > 1 || column + 1 == columns;
                if cluster.column == column && terminal.joins && (has_room || !shown.is_empty()) {
                    assert_eq!(shown, &cluster.text, "at {row}, {column}");
                }
            } else if cell.is_wide_continuation() {
                assert_eq!(shown, COVERED, "at {row}, {column}");
            } else {
                assert_eq!(
                    shown.trim_end(),
                    cell.contents().trim_end(),
                    "at {row}, {column}"
                );
            }
        }
    }

    fn after(state: &TerminalState, output: &str) -> TerminalState {
        state.with_test_output(output.as_bytes())
    }

    #[test]
    fn characters_of_another_width_do_not_move_the_text_after_them() {
        let start = TerminalState::new(20, 3).unwrap();
        for (text, shown) in [
            // A flag, which mosh takes for two characters.
            ("\u{1f1f3}\u{1f1f1} NL", "\u{1f1f3}\u{1f1f1}< NL"),
            // Programs count two columns for these, and mosh one.
            ("\u{26a0}\u{fe0f} a", "\u{26a0}\u{fe0f}< a"),
            (
                "\u{26a0}\u{fe0f}a\u{2714}\u{fe0f}b",
                "\u{26a0}\u{fe0f}<a\u{2714}\u{fe0f}<b",
            ),
            ("\u{1f44d}\u{1f3fd}a", "\u{1f44d}\u{1f3fd}<  a"),
            (
                "\u{1f468}\u{200d}\u{1f4bb}a",
                "\u{1f468}\u{200d}\u{1f4bb}<  a",
            ),
            ("1\u{fe0f}\u{20e3} a", "1\u{fe0f}\u{20e3}< a"),
            ("\u{4e2d}e\u{301}\u{2502}", "\u{4e2d}<e\u{301}\u{2502}"),
        ] {
            let state = after(&start, text);
            for output in [
                TerminalPainter::full(&state).unwrap(),
                TerminalPainter::incremental(&start, &state).unwrap(),
            ] {
                let mut terminal = Terminal::new(3, 20, joined);
                terminal.show(&output);
                assert_eq!(terminal.text(0), shown, "{text:?}");
                // The cursor remains behind the text.
                let end = terminal.cells[0]
                    .iter()
                    .rposition(|cell| !cell.trim().is_empty());
                assert_eq!(terminal.column, end.unwrap() + 1, "{text:?}");
            }
        }
    }

    #[test]
    fn a_full_last_row_does_not_scroll() {
        let start = TerminalState::new(10, 2).unwrap();
        for (text, shown) in [
            // Without room, only the narrow form fits.
            ("\u{26a0}\u{fe0f}bcdefghij", "\u{26a0}bcdefghij"),
            ("abcdefghi\u{26a0}\u{fe0f}", "abcdefghi\u{26a0}"),
            // Just enough room.
            ("\u{26a0}\u{fe0f}bcdefghi", "\u{26a0}\u{fe0f}<bcdefghi"),
            ("abcdefgh\u{26a0}\u{fe0f}", "abcdefgh\u{26a0}\u{fe0f}<"),
            ("abcdefgh\u{1f1f3}\u{1f1f1}", "abcdefgh\u{1f1f3}\u{1f1f1}<"),
        ] {
            let state = after(&start, &format!("top\x1b[2;1H{text}\x1b[1;4H"));
            let mut terminal = Terminal::new(2, 10, joined);
            terminal.show(&TerminalPainter::full(&start).unwrap());
            terminal.show(&TerminalPainter::incremental(&start, &state).unwrap());
            assert_shows(&terminal, &state);
            terminal.show(&TerminalPainter::full(&state).unwrap());
            assert_shows(&terminal, &state);
            assert_eq!(terminal.text(0), "top");
            assert_eq!(terminal.text(1), shown);
            assert!(terminal.wraps);
        }
    }

    #[test]
    fn certain_text_is_painted_as_one() {
        let start = TerminalState::new(20, 2).unwrap();
        let state = after(&start, "\u{2502} caf\u{e9} \u{4e2d}\u{6587} \u{e0b0}");
        assert!(Layers::of(state.screen()).is_none());
        assert_eq!(
            TerminalPainter::incremental(&start, &state).unwrap(),
            state.screen().state_diff(start.screen())
        );
    }

    proptest! {
        #![proptest_config(ProptestConfig::with_cases(256))]

        #[test]
        fn every_terminal_shows_the_same_text(
            frames in prop::collection::vec(
                prop::collection::vec(
                    (1_u16..5, 1_u16..9, prop::collection::vec(prop::sample::select(vec![
                        "a", "b", " ", "\u{2502}", "\u{4e2d}", "\u{2733}", "\u{26a0}\u{fe0f}",
                        "\u{1f1f3}", "\u{1f44d}", "\u{1f3fd}", "\u{1f468}\u{200d}", "e\u{301}",
                        "\x1b[K", "\x1b[31m", "\x1b[m", "\x1b[4m",
                        "\x1b]8;;https://a\x1b\\", "\x1b]8;id=b;https://b;c\x07", "\x1b]8;;\x1b\\",
                    ]), 0..12)),
                    0..4,
                ),
                1..6,
            )
        ) {
            for (width_of, joins) in [
                (joined as fn(&str) -> usize, true),
                (all_narrow, true),
                (all_wide, true),
                (all_wide, false),
            ] {
                let mut state = TerminalState::new(8, 4).unwrap();
                let mut terminal = Terminal::new(4, 8, width_of);
                terminal.joins = joins;
                terminal.show(&TerminalPainter::full(&state).unwrap());
                for frame in &frames {
                    let output: String = frame
                        .iter()
                        .map(|(row, column, text)| format!("\x1b[{row};{column}H{}", text.concat()))
                        .collect();
                    let next = after(&state, &output);
                    terminal.show(&TerminalPainter::incremental(&state, &next).unwrap());
                    assert_shows(&terminal, &next);
                    state = next;
                }
            }
        }
    }
}
