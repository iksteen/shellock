use core::fmt;
use std::sync::Arc;

use super::{TerminalDifference, TerminalError, TerminalOperation};
use crate::limits::{MAX_TERMINAL_COLUMNS, MAX_TERMINAL_ROWS, MAX_TERMINAL_VISIBLE_CELLS};

#[derive(Clone, serde::Serialize, serde::Deserialize)]
pub(crate) struct TerminalState {
    screen: vt100::Screen,
    echo_acknowledgement: Option<u64>,
    /// What a remote program last asked to copy, in base64. Not part of a snapshot: what was
    /// copied before that must not be copied once more.
    ///
    /// Copying the same text twice in a row arrives here once: mosh-server compares the text
    /// with that of the last state it sent, and sends nothing if it is equal.
    #[serde(skip)]
    clipboard: Option<Arc<[u8]>>,
}

/// Where stock mosh-server cuts a request off, without its `52;c;`.
const MAX_CLIPBOARD_BYTES: usize = 16 * 1024 - 5;

#[derive(Default)]
struct Copied(Option<Arc<[u8]>>);

impl vt100::Callbacks for Copied {
    fn copy_to_clipboard(&mut self, _: &mut vt100::Screen, _selection: &[u8], data: &[u8]) {
        // Half of a text is worse than none, as nobody would notice.
        if data.len() < MAX_CLIPBOARD_BYTES {
            self.0 = Some(data.into());
        }
    }
}

impl fmt::Debug for TerminalState {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        let (rows, columns) = self.screen.size();
        formatter
            .debug_struct("TerminalState")
            .field("rows", &rows)
            .field("columns", &columns)
            .field("echo_acknowledgement", &self.echo_acknowledgement)
            .field("contents", &"[REDACTED]")
            .field("clipboard", &self.clipboard.as_ref().map(|data| data.len()))
            .finish()
    }
}

impl TerminalState {
    pub(crate) fn new(columns: u32, rows: u32) -> Result<Self, TerminalError> {
        let (rows, columns) = checked_size(columns, rows)?;
        Ok(Self {
            screen: vt100::Parser::new(rows, columns, 0).screen().clone(),
            echo_acknowledgement: None,
            clipboard: None,
        })
    }

    pub(crate) fn apply(&self, difference: &TerminalDifference) -> Result<Self, TerminalError> {
        let mut next = self.clone();
        for operation in &difference.operations {
            match operation {
                TerminalOperation::HostBytes(bytes) => next.apply_host_bytes(bytes)?,
                TerminalOperation::Resize { columns, rows } => {
                    let (rows, columns) = checked_size(*columns, *rows)?;
                    next.screen.set_size(rows, columns);
                }
                TerminalOperation::EchoAcknowledgement(number) => {
                    if next
                        .echo_acknowledgement
                        .is_some_and(|current| *number < current)
                    {
                        return Err(TerminalError::InvalidOperation);
                    }
                    next.echo_acknowledgement = Some(*number);
                }
            }
        }
        Ok(next)
    }

    /// What a terminal of another size shows until the server knows of that size.
    pub(crate) fn fitted(&self, columns: u32, rows: u32) -> Result<Self, TerminalError> {
        let (rows, columns) = checked_size(columns, rows)?;
        let mut fitted = self.clone();
        if fitted.screen.size() != (rows, columns) {
            fitted.screen.fit(rows, columns);
        }
        Ok(fitted)
    }

    pub(crate) const fn screen(&self) -> &vt100::Screen {
        &self.screen
    }

    pub(crate) const fn clipboard(&self) -> Option<&Arc<[u8]>> {
        self.clipboard.as_ref()
    }

    pub(crate) const fn echo_acknowledgement(&self) -> Option<u64> {
        self.echo_acknowledgement
    }

    #[cfg(test)]
    pub(crate) fn with_test_echo_acknowledgement(mut self, number: u64) -> Self {
        self.echo_acknowledgement = Some(number);
        self
    }

    #[cfg(test)]
    pub(crate) fn with_test_output(&self, bytes: &[u8]) -> Self {
        let mut next = self.clone();
        next.apply_host_bytes(bytes).unwrap();
        next
    }

    pub(crate) fn with_predicted_ascii(&self, byte: u8) -> Result<Self, TerminalError> {
        debug_assert!(byte.is_ascii_graphic() || byte == b' ');
        let mut predicted = self.clone();
        predicted.apply_host_bytes(&[byte])?;
        Ok(predicted)
    }

    pub(crate) fn display_equivalent(&self, other: &Self) -> bool {
        self.screen.state_formatted() == other.screen.state_formatted()
    }

    fn apply_host_bytes(&mut self, bytes: &[u8]) -> Result<(), TerminalError> {
        validate_host_bytes(bytes)?;
        let (rows, columns) = self.screen.size();
        // Sequences the screen does not model and
        // combining characters beyond a cell's capacity are dropped. They come from
        // remote programs, so they must not be able to end the Session.
        let mut parser = vt100::Parser::new_with_callbacks(rows, columns, 0, Copied::default());
        *parser.screen_mut() = self.screen.clone();
        parser.process(bytes);
        self.screen = parser.screen().clone();
        if let Some(copied) = &parser.callbacks().0 {
            self.clipboard = Some(Arc::clone(copied));
        }
        Ok(())
    }
}

pub(crate) fn is_valid_size(columns: u32, rows: u32) -> bool {
    checked_size(columns, rows).is_ok()
}

fn checked_size(columns: u32, rows: u32) -> Result<(u16, u16), TerminalError> {
    let cells = usize::try_from(columns)
        .ok()
        .and_then(|columns| usize::try_from(rows).ok().map(|rows| columns * rows));
    if columns == 0
        || columns > MAX_TERMINAL_COLUMNS
        || rows == 0
        || rows > MAX_TERMINAL_ROWS
        || cells.is_none_or(|cells| cells > MAX_TERMINAL_VISIBLE_CELLS)
    {
        return Err(TerminalError::InvalidTerminalSize);
    }
    Ok((
        u16::try_from(rows).map_err(|_| TerminalError::InvalidTerminalSize)?,
        u16::try_from(columns).map_err(|_| TerminalError::InvalidTerminalSize)?,
    ))
}

fn validate_host_bytes(bytes: &[u8]) -> Result<(), TerminalError> {
    core::str::from_utf8(bytes).map_err(|_| TerminalError::InvalidUtf8)?;
    let mut parser = vte::Parser::new();
    let mut counter = PrintCounter::default();
    parser.advance(&mut counter, bytes);
    let prints_before_sentinel = counter.prints;
    parser.advance(&mut counter, b"X");
    if counter.prints != prints_before_sentinel + 1 || counter.last_printed != Some('X') {
        return Err(TerminalError::IncompleteSequence);
    }
    Ok(())
}

/// Detects whether a byte string ends inside an escape sequence.
#[derive(Default)]
struct PrintCounter {
    prints: usize,
    last_printed: Option<char>,
}

impl vte::Perform for PrintCounter {
    fn print(&mut self, character: char) {
        self.prints += 1;
        self.last_printed = Some(character);
    }
}

#[cfg(test)]
mod tests {
    use proptest::prelude::*;
    use prost::Message as _;

    use super::*;
    use crate::terminal::{
        WireEchoAcknowledgement, WireHostBytes, WireHostDifference, WireHostOperation, WireHostSize,
    };

    fn difference(operations: Vec<WireHostOperation>) -> TerminalDifference {
        TerminalDifference::decode(&WireHostDifference { operations }.encode_to_vec()).unwrap()
    }

    fn host_bytes(bytes: &[u8]) -> WireHostOperation {
        WireHostOperation {
            host_bytes: Some(WireHostBytes {
                bytes: bytes.to_vec(),
            }),
            size: None,
            echo_acknowledgement: None,
        }
    }

    #[test]
    fn applies_host_bytes_resize_and_echo_in_wire_order() {
        let initial = TerminalState::new(80, 24).unwrap();
        let next = initial
            .apply(&difference(vec![
                host_bytes("A中Z".as_bytes()),
                WireHostOperation {
                    host_bytes: None,
                    size: Some(WireHostSize {
                        columns: 81,
                        rows: 25,
                    }),
                    echo_acknowledgement: None,
                },
                WireHostOperation {
                    host_bytes: None,
                    size: None,
                    echo_acknowledgement: Some(WireEchoAcknowledgement { number: 9 }),
                },
                host_bytes(b"!"),
            ]))
            .unwrap();

        assert_eq!(next.screen.size(), (25, 81));
        assert_eq!(next.screen.cell(0, 0).unwrap().contents(), "A");
        assert_eq!(next.screen.cell(0, 1).unwrap().contents(), "中");
        assert!(next.screen.cell(0, 2).unwrap().is_wide_continuation());
        assert_eq!(next.screen.cell(0, 3).unwrap().contents(), "Z");
        assert_eq!(next.screen.cell(0, 4).unwrap().contents(), "!");
        assert_eq!(next.echo_acknowledgement(), Some(9));
        assert_eq!(initial.screen.size(), (24, 80));
        assert_eq!(initial.echo_acknowledgement(), None);
        assert!(!initial.screen.cell(0, 0).unwrap().has_contents());

        let later = next.apply(&difference(vec![host_bytes(b"later")])).unwrap();
        assert_eq!(later.echo_acknowledgement(), Some(9));
    }

    #[test]
    fn rejects_decreasing_echo_acknowledgements() {
        let acknowledged = TerminalState::new(80, 24)
            .unwrap()
            .apply(&difference(vec![WireHostOperation {
                host_bytes: None,
                size: None,
                echo_acknowledgement: Some(WireEchoAcknowledgement { number: 9 }),
            }]))
            .unwrap();

        assert_eq!(
            acknowledged
                .apply(&difference(vec![WireHostOperation {
                    host_bytes: None,
                    size: None,
                    echo_acknowledgement: Some(WireEchoAcknowledgement { number: 8 }),
                }]))
                .unwrap_err(),
            TerminalError::InvalidOperation
        );
    }

    #[test]
    fn preserves_bounded_combining_characters() {
        let state = TerminalState::new(80, 24)
            .unwrap()
            .apply(&difference(vec![host_bytes("e\u{301}".as_bytes())]))
            .unwrap();
        assert_eq!(state.screen.cell(0, 0).unwrap().contents(), "e\u{301}");

        let eight_scalars = format!("e{}", "\u{301}".repeat(7));
        assert!(
            TerminalState::new(80, 24)
                .unwrap()
                .apply(&difference(vec![host_bytes(eight_scalars.as_bytes())]))
                .is_ok()
        );
    }

    #[test]
    fn preserves_valid_replacement_character_and_cursor_position() {
        let state = TerminalState::new(80, 24)
            .unwrap()
            .apply(&difference(vec![host_bytes(
                "BEFORE-\u{fffd}-AFTER".as_bytes(),
            )]))
            .unwrap();

        assert_eq!(state.screen.contents(), "BEFORE-\u{fffd}-AFTER");
        assert_eq!(state.screen.cell(0, 7).unwrap().contents(), "\u{fffd}");
        assert_eq!(state.screen.cursor_position(), (0, 14));

        let continued = state.apply(&difference(vec![host_bytes(b"Z")])).unwrap();
        assert_eq!(continued.screen.contents(), "BEFORE-\u{fffd}-AFTERZ");
        assert_eq!(continued.screen.cursor_position(), (0, 15));
    }

    #[test]
    fn accepts_semicolons_in_stock_window_titles_without_a_system_effect() {
        let initial = TerminalState::new(80, 24).unwrap();
        for selector in [b'0', b'1', b'2'] {
            let bytes = [b"\x1b]".as_slice(), &[selector], b";hello;world\x07X"].concat();
            let next = initial
                .apply(&difference(vec![host_bytes(&bytes)]))
                .unwrap();
            assert_eq!(next.screen.contents(), "X");
            assert_eq!(next.screen.cursor_position(), (0, 1));
            assert!(
                !next
                    .screen
                    .state_formatted()
                    .windows(2)
                    .any(|s| s == b"\x1b]")
            );
        }
    }

    #[test]
    fn title_callbacks_receive_the_complete_semicolon_separated_text() {
        #[derive(Default)]
        struct Titles {
            icon: Vec<u8>,
            title: Vec<u8>,
        }

        impl vt100::Callbacks for Titles {
            fn set_window_icon_name(&mut self, _: &mut vt100::Screen, icon: &[u8]) {
                self.icon = icon.to_vec();
            }

            fn set_window_title(&mut self, _: &mut vt100::Screen, title: &[u8]) {
                self.title = title.to_vec();
            }
        }

        let mut parser = vt100::Parser::new_with_callbacks(24, 80, 0, Titles::default());
        parser.process(b"\x1b]0;hello;world\x07");
        assert_eq!(parser.callbacks().icon, b"hello;world");
        assert_eq!(parser.callbacks().title, b"hello;world");
        parser.process("\x1b]1;中;文\x07".as_bytes());
        assert_eq!(parser.callbacks().icon, "中;文".as_bytes());
        parser.process(b"\x1b]2;one;two;three\x07");
        assert_eq!(parser.callbacks().title, b"one;two;three");
    }

    #[test]
    fn stock_blink_hidden_and_reverse_video_are_represented_in_screen_state() {
        let initial = TerminalState::new(80, 24).unwrap();
        let active = initial
            .apply(&difference(vec![host_bytes(b"\x1b[5mX\x1b[8mY\x1b[?5h")]))
            .unwrap();
        let formatted = active.screen.state_formatted();
        assert!(formatted.windows(4).any(|s| s == b"[5mX"));
        assert!(formatted.windows(4).any(|s| s == b"[8mY"));
        assert!(formatted.windows(3).any(|s| s == b"?5h"));
        assert!(active.screen.reverse_video());
        let blink = active.screen.cell(0, 0).unwrap();
        assert!(blink.blink());
        assert!(!blink.hidden());
        let hidden = active.screen.cell(0, 1).unwrap();
        assert!(hidden.blink());
        assert!(hidden.hidden());
        assert!(!hidden.inverse());

        let reset = active
            .apply(&difference(vec![host_bytes(b"\x1b[25m\x1b[28m\x1b[?5lZ")]))
            .unwrap();
        assert_eq!(reset.screen.contents(), "XYZ");
        assert!(!reset.screen.reverse_video());
        assert!(!reset.screen.cell(0, 2).unwrap().blink());
        assert!(!reset.screen.cell(0, 2).unwrap().hidden());
        let diff = reset.screen.state_diff(&active.screen);
        assert!(diff.windows(3).any(|s| s == b"?5l"));
    }

    #[test]
    fn server_spacing_characters_occupy_cells_at_start_and_after_text() {
        for (character, width) in [
            ('\u{0605}', 1),
            ('\u{070f}', 1),
            ('\u{08e2}', 1),
            ('\u{09be}', 1),
            ('\u{17a4}', 1),
            ('\u{17d8}', 1),
            ('\u{302e}', 2),
            ('\u{3248}', 2),
        ] {
            let text = format!("{character}-AFTER");
            let state = TerminalState::new(80, 24)
                .unwrap()
                .apply(&difference(vec![host_bytes(text.as_bytes())]))
                .unwrap();
            assert_eq!(
                state.screen.cell(0, 0).unwrap().contents(),
                character.to_string()
            );
            assert_eq!(state.screen.cell(0, width).unwrap().contents(), "-");
            assert_eq!(state.screen.cursor_position(), (0, width + 6));

            let following = format!("X{character}-AFTER");
            let state = TerminalState::new(80, 24)
                .unwrap()
                .apply(&difference(vec![host_bytes(following.as_bytes())]))
                .unwrap();
            assert_eq!(
                state.screen.cell(0, 1).unwrap().contents(),
                character.to_string()
            );
            assert_eq!(state.screen.cell(0, 1 + width).unwrap().contents(), "-");
            assert_eq!(state.screen.cursor_position(), (0, width + 7));
        }
    }

    #[test]
    fn preserves_printable_unicode_categories_without_special_cases() {
        let samples = [
            ("A", 1),         // ASCII
            ("é", 1),         // precomposed Latin
            ("Ω", 1),         // Greek
            ("م", 1),         // Arabic
            ("क", 1),         // Devanagari
            ("中", 2),        // CJK
            ("🙂", 2),        // supplementary-plane emoji
            ("\u{10437}", 1), // supplementary-plane letter
            ("\u{e000}", 1),  // private-use scalar
            ("\u{fffd}", 1),  // replacement character
            ("\u{a0}", 1),    // nonbreaking space
        ];

        for (sample, width) in samples {
            let text = format!("X{sample}Y");
            let state = TerminalState::new(80, 24)
                .unwrap()
                .apply(&difference(vec![host_bytes(text.as_bytes())]))
                .unwrap();
            assert_eq!(state.screen.cell(0, 1).unwrap().contents(), sample);
            assert_eq!(state.screen.cursor_position(), (0, 2 + width));
            assert_eq!(state.screen.cell(0, 1 + width).unwrap().contents(), "Y");
        }

        for cluster in ["e\u{301}", "x\u{200d}", "x\u{fe0f}", "x\u{2d7f}"] {
            let state = TerminalState::new(80, 24)
                .unwrap()
                .apply(&difference(vec![host_bytes(cluster.as_bytes())]))
                .unwrap();
            assert_eq!(state.screen.cell(0, 0).unwrap().contents(), cluster);
            assert_eq!(state.screen.cursor_position(), (0, 1));
        }
    }

    #[test]
    fn input_the_screen_cannot_represent_is_dropped() {
        let stable = TerminalState::new(80, 24)
            .unwrap()
            .apply(&difference(vec![host_bytes(b"stable")]))
            .unwrap();
        let combining = format!("\r\ne{}", "\u{301}".repeat(100));
        let wide_combining = format!("\r\ne{}", "\u{1ab0}".repeat(100));
        for bytes in [
            b"\x1b[?1001h".as_slice(),
            b"\x1b[?1015h\x1b[?1015l",
            b"\x1b[999z",
            b"\x1b]52;c;%%%\x07",
            b"\x1b]52;c;aGVsbG8=\x07",
            b"\x1bP+q544e\x1b\\",
            b"\x7f",
            "\u{80}\u{9f}".as_bytes(),
            "\x1b[H\u{301}".as_bytes(),
            combining.as_bytes(),
            wide_combining.as_bytes(),
        ] {
            let state = stable.apply(&difference(vec![host_bytes(bytes)])).unwrap();
            assert!(
                state.screen.contents().starts_with("stable"),
                "{bytes:?}: {:?}",
                state.screen.contents()
            );
            let after = state
                .apply(&difference(vec![host_bytes(b"\x1b[5;1Hafter")]))
                .unwrap();
            assert!(after.screen.contents().contains("after"), "{bytes:?}");
        }
    }

    #[test]
    fn rejects_invalid_and_incomplete_input() {
        let state = TerminalState::new(80, 24).unwrap();
        assert_eq!(
            state
                .apply(&difference(vec![host_bytes(&[0xff])]))
                .unwrap_err(),
            TerminalError::InvalidUtf8
        );
        assert_eq!(
            state
                .apply(&difference(vec![host_bytes(b"\x1b[")]))
                .unwrap_err(),
            TerminalError::IncompleteSequence
        );
    }

    #[test]
    fn validates_terminal_dimensions_and_visible_cells() {
        assert_eq!(
            TerminalState::new(0, 24).unwrap_err(),
            TerminalError::InvalidTerminalSize
        );
        assert_eq!(
            TerminalState::new(MAX_TERMINAL_COLUMNS + 1, 24).unwrap_err(),
            TerminalError::InvalidTerminalSize
        );
        assert_eq!(
            TerminalState::new(500, 200).unwrap().screen.size(),
            (200, 500)
        );
    }

    #[test]
    fn drops_system_effects_from_authoritative_state() {
        let state = TerminalState::new(80, 24)
            .unwrap()
            .apply(&difference(vec![host_bytes(
                b"A\x07\x1b]2;secret title\x07\x1b]52;c;c2VjcmV0\x07B",
            )]))
            .unwrap();
        assert_eq!(state.screen.contents(), "AB");
    }

    #[test]
    fn keeps_what_was_copied_last_apart_from_the_screen() {
        let state = TerminalState::new(80, 24).unwrap();
        assert!(state.clipboard().is_none());
        let copied = state
            .apply(&difference(vec![host_bytes(
                b"A\x1b]52;c;Zmlyc3Q=\x07\x1b]52;c;c2Vjb25k\x07B",
            )]))
            .unwrap();
        assert_eq!(copied.clipboard().unwrap()[..], b"c2Vjb25k"[..]);
        assert_eq!(copied.screen.contents(), "AB");
        // Neither other output, nor questions, nor invalid or truncated requests change it.
        let truncated = format!("\x1b]52;c;{}\x07", "A".repeat(MAX_CLIPBOARD_BYTES));
        for bytes in [
            b"C".as_slice(),
            b"\x1b]52;c;?\x07",
            b"\x1b]52;c;%%%\x07",
            truncated.as_bytes(),
        ] {
            let next = copied.apply(&difference(vec![host_bytes(bytes)])).unwrap();
            assert_eq!(next.clipboard(), copied.clipboard());
        }
    }

    #[test]
    fn a_smaller_terminal_shows_the_rows_around_the_cursor() {
        let state = TerminalState::new(6, 4)
            .unwrap()
            .with_test_output("one\r\ntwo\r\nthree\u{4e2d}x\r\nfour".as_bytes());
        assert_eq!(state.screen.contents(), "two\nthree\n中x\nfour");
        let small = state.fitted(5, 2).unwrap();
        assert_eq!(small.screen.contents(), "中x\nfour");
        assert_eq!(small.screen.cursor_position(), (1, 4));
        // Half of a wide character does not remain.
        assert_eq!(state.fitted(1, 2).unwrap().screen.contents(), "\nf");
        let top = state.with_test_output(b"\x1b[1;2H").fitted(8, 2).unwrap();
        assert_eq!(top.screen.contents(), "two\nthree");
        assert_eq!(top.screen.cursor_position(), (0, 1));
        let larger = state.fitted(8, 6).unwrap();
        assert_eq!(larger.screen.contents(), "two\nthree\n中x\nfour");
        assert_eq!(larger.screen.size(), (6, 8));
        assert!(state.fitted(0, 2).is_err());
    }

    #[test]
    fn suppresses_verified_focus_reporting_toggles() {
        let state = TerminalState::new(80, 24).unwrap();
        for toggle in [b"\x1b[?1004h".as_slice(), b"\x1b[?1004l"] {
            let next = state.apply(&difference(vec![host_bytes(toggle)])).unwrap();
            assert_eq!(next.screen.contents(), state.screen.contents());
        }
    }

    proptest! {
        #![proptest_config(ProptestConfig::with_cases(64))]

        #[test]
        fn ordered_ascii_chunks_converge_to_the_concatenated_update(
            chunks in prop::collection::vec(
                prop::collection::vec(0x20_u8..0x7f, 0..32),
                1..16,
            )
        ) {
            let operations = chunks.iter().map(|chunk| host_bytes(chunk)).collect();
            let chunked = TerminalState::new(80, 24)
                .unwrap()
                .apply(&difference(operations))
                .unwrap();
            let concatenated = chunks.concat();
            let single = TerminalState::new(80, 24)
                .unwrap()
                .apply(&difference(vec![host_bytes(&concatenated)]))
                .unwrap();

            prop_assert_eq!(
                chunked.screen.state_formatted(),
                single.screen.state_formatted()
            );
        }
    }

    fn link_at(state: &TerminalState, row: u16, column: u16) -> Option<&str> {
        let cell = state.screen.cell(row, column).unwrap();
        state.screen.links().uri(cell.attrs().link)
    }

    #[test]
    fn keeps_the_links_of_text() {
        let state = TerminalState::new(20, 2)
            .unwrap()
            .with_test_output(b"a\x1b]8;id=1;https://x.org/a;b\x1b\\link\x1b]8;;\x07z");
        assert_eq!(state.screen.contents(), "alinkz");
        assert_eq!(link_at(&state, 0, 0), None);
        for column in 1..5 {
            assert_eq!(link_at(&state, 0, column), Some("https://x.org/a;b"));
        }
        assert_eq!(link_at(&state, 0, 5), None);

        // Erasing keeps colors, but not the link.
        let erased = state.with_test_output(b"\x1b]8;;https://y\x1b\\\x1b[1;3H\x1b[K");
        assert_eq!(link_at(&erased, 0, 1), Some("https://x.org/a;b"));
        assert_eq!(link_at(&erased, 0, 2), None);
        let printed = erased.with_test_output(b"q");
        assert_eq!(link_at(&printed, 0, 2), Some("https://y"));
    }

    #[test]
    fn refuses_odd_links_and_keeps_the_table_small() {
        let long = format!("https://x/{}", "a".repeat(vt100::links::MAX_URI_BYTES));
        for uri in [long.as_str(), "https://x/\u{85}", "https://x/\u{7f}"] {
            let output = format!("\x1b]8;;{uri}\x1b\\a");
            let state = TerminalState::new(20, 2)
                .unwrap()
                .with_test_output(output.as_bytes());
            assert_eq!(state.screen.contents(), "a");
            assert_eq!(link_at(&state, 0, 0), None);
        }

        // Links that no cell has any more make room for new ones.
        let mut state = TerminalState::new(20, 2).unwrap();
        for number in 0..1000 {
            let output = format!("\x1b[H\x1b]8;;https://x/{number}\x1b\\a");
            state = state.with_test_output(output.as_bytes());
            let expected = format!("https://x/{number}");
            assert_eq!(link_at(&state, 0, 0), Some(expected.as_str()));
        }
    }

    #[test]
    fn saved_states_stay_the_same_with_links() {
        let plain = TerminalState::new(20, 2).unwrap().with_test_output(b"abc");
        let linked = TerminalState::new(20, 2)
            .unwrap()
            .with_test_output(b"a\x1b]8;;https://x\x1b\\bc");
        assert_eq!(
            postcard::to_stdvec(&plain).unwrap(),
            postcard::to_stdvec(&linked).unwrap()
        );
    }
}
