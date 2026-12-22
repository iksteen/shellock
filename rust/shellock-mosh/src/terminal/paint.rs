use super::TerminalState;
use super::clusters::{self, Layers};
use crate::limits::MAX_OUTPUT_CHUNK_BYTES;

const INITIAL_PROFILE_POLICY_RESET: &[u8] = b"\x1b[?1001l\x1b[?1004l\x1b[?1015l";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum PaintError {
    OutputTooLarge,
}

pub(crate) struct TerminalPainter;

impl TerminalPainter {
    pub(crate) fn full(state: &TerminalState) -> Result<Vec<u8>, PaintError> {
        let layers = Layers::of(state.screen());
        let text = layers
            .as_ref()
            .map_or(state.screen(), |layers| &layers.text);
        let mut output = INITIAL_PROFILE_POLICY_RESET.to_vec();
        output.extend(text.state_formatted());
        if let Some(layers) = &layers {
            output.extend(layers.paint());
        }
        finished(&output)
    }

    pub(crate) fn incremental(
        previous: &TerminalState,
        current: &TerminalState,
    ) -> Result<Vec<u8>, PaintError> {
        if previous.screen().size() != current.screen().size() {
            return Self::full(current);
        }
        finished(&clusters::difference(previous.screen(), current.screen()))
    }
}

/// Passes on what a remote program asked to copy. Only of base64 characters, see `vt100`.
pub(crate) fn copy_request(data: &[u8]) -> Vec<u8> {
    [b"\x1b]52;c;", data, b"\x07"].concat()
}

fn finished(output: &[u8]) -> Result<Vec<u8>, PaintError> {
    let linked = links_in_runs(output, true);
    if linked.len() <= MAX_OUTPUT_CHUNK_BYTES {
        return Ok(linked);
    }
    // A program can make many short links.
    bounded(links_in_runs(output, false))
}

/// Keeps every link to one run of text, which the cursor goes through without moving elsewhere:
/// a terminal that only knows where a link starts and where it ends needs that. Ends the link
/// before anything that is not text, and starts it again before the text that follows. Leaves out
/// all links if `keep` is false.
fn links_in_runs(output: &[u8], keep: bool) -> Vec<u8> {
    const END: &[u8] = b"\x1b]8;;\x1b\\";
    let mut result = Vec::with_capacity(output.len());
    // The address of the link that text has, and whether the terminal has it now.
    let mut link: Option<&[u8]> = None;
    let mut shown = false;
    let mut start = 0;
    while start < output.len() {
        let end = sequence_end(output, start);
        if end == start {
            if let Some(uri) = link.filter(|_| keep && !shown) {
                result.extend_from_slice(b"\x1b]8;;");
                result.extend_from_slice(uri);
                result.extend_from_slice(b"\x1b\\");
                shown = true;
            }
            result.push(output[start]);
            start += 1;
            continue;
        }
        let sequence = &output[start..end];
        if shown {
            result.extend_from_slice(END);
            shown = false;
        }
        match hyperlink(sequence) {
            Some(uri) => link = Some(uri).filter(|uri| !uri.is_empty()),
            None => result.extend_from_slice(sequence),
        }
        start = end;
    }
    if shown {
        result.extend_from_slice(END);
    }
    result
}

/// Where the control sequence or character at `start` ends, or `start` if it is text.
fn sequence_end(output: &[u8], start: usize) -> usize {
    let find = |from: usize, ends: &dyn Fn(usize) -> Option<usize>| {
        (from..output.len()).find_map(ends).unwrap_or(output.len())
    };
    match output[start] {
        0x1b => match output.get(start + 1) {
            Some(b'[') => find(start + 2, &|at| {
                (0x40..=0x7e).contains(&output[at]).then_some(at + 1)
            }),
            Some(b']' | b'P' | b'_' | b'^' | b'X') => find(start + 2, &|at| match output[at] {
                0x07 => Some(at + 1),
                0x1b if output.get(at + 1) == Some(&b'\\') => Some(at + 2),
                _ => None,
            }),
            Some(_) => find(start + 1, &|at| {
                (!(0x20..=0x2f).contains(&output[at])).then_some(at + 1)
            }),
            None => start + 1,
        },
        0x00..=0x1f | 0x7f => start + 1,
        _ => start,
    }
}

/// The address of an OSC 8 link, which is empty at its end.
fn hyperlink(sequence: &[u8]) -> Option<&[u8]> {
    let rest = sequence.strip_prefix(b"\x1b]8;")?;
    let rest = rest
        .strip_suffix(b"\x1b\\")
        .or_else(|| rest.strip_suffix(b"\x07"))?;
    let (_parameters, uri) = rest.split_at(rest.iter().position(|byte| *byte == b';')?);
    Some(&uri[1..])
}

fn bounded(output: Vec<u8>) -> Result<Vec<u8>, PaintError> {
    if output.len() > MAX_OUTPUT_CHUNK_BYTES {
        return Err(PaintError::OutputTooLarge);
    }
    Ok(output)
}

#[cfg(test)]
mod tests {
    use prost::Message as _;

    use super::*;
    use crate::terminal::{
        TerminalDifference, WireHostBytes, WireHostDifference, WireHostOperation, WireHostSize,
    };

    fn apply(state: &TerminalState, bytes: &[u8]) -> TerminalState {
        let wire = WireHostDifference {
            operations: vec![WireHostOperation {
                host_bytes: Some(WireHostBytes {
                    bytes: bytes.to_vec(),
                }),
                size: None,
                echo_acknowledgement: None,
            }],
        }
        .encode_to_vec();
        state
            .apply(&TerminalDifference::decode(&wire).unwrap())
            .unwrap()
    }

    fn assert_repaints(source: &TerminalState, paint: &[u8]) {
        let (rows, columns) = source.screen().size();
        let mut projection = vt100::Parser::new(rows, columns, 0);
        projection.process(paint);
        assert_eq!(
            projection.screen().state_formatted(),
            source.screen().state_formatted()
        );
    }

    /// Spaces and empty cells look the same.
    fn assert_looks_like(source: &TerminalState, projection: &vt100::Screen) {
        let source = source.screen();
        assert_eq!(projection.cursor_position(), source.cursor_position());
        let (rows, columns) = source.size();
        for (row, column) in (0..rows).flat_map(|row| (0..columns).map(move |column| (row, column)))
        {
            let cell = |screen: &vt100::Screen| {
                let cell = screen.cell(row, column).unwrap();
                (cell.contents().trim_end().to_owned(), *cell.attrs())
            };
            assert_eq!(cell(projection), cell(source), "at {row}, {column}");
        }
    }

    #[test]
    fn full_repaint_is_self_contained_and_has_no_system_effects() {
        let state = apply(
            &TerminalState::new(80, 24).unwrap(),
            b"\x1b[31mA\x1b[0m\x07\x1b]2;secret title\x07B",
        );
        let paint = TerminalPainter::full(&state).unwrap();
        assert_repaints(&state, &paint);
        assert!(!paint.contains(&0x07));
        assert!(!paint.windows(2).any(|bytes| bytes == b"]2"));
        assert!(!paint.windows(2).any(|bytes| bytes == b"]52"));
        assert!(paint.starts_with(INITIAL_PROFILE_POLICY_RESET));
    }

    #[test]
    fn incremental_repaint_transforms_the_previous_projection() {
        let previous = apply(&TerminalState::new(80, 24).unwrap(), b"first");
        let current = apply(&previous, b"\rsecond");
        let mut projection = vt100::Parser::new(24, 80, 0);
        projection.process(&TerminalPainter::full(&previous).unwrap());
        projection.process(&TerminalPainter::incremental(&previous, &current).unwrap());
        assert_eq!(
            projection.screen().state_formatted(),
            current.screen().state_formatted()
        );
    }

    #[test]
    fn replacement_character_survives_full_and_incremental_repaint() {
        let previous = apply(&TerminalState::new(80, 24).unwrap(), b"BEFORE-");
        let current = apply(&previous, "\u{fffd}-AFTER".as_bytes());
        let full = TerminalPainter::full(&current).unwrap();
        assert!(full.windows(3).any(|bytes| bytes == "\u{fffd}".as_bytes()));
        assert_repaints(&current, &full);

        let mut projection = vt100::Parser::new(24, 80, 0);
        projection.process(&TerminalPainter::full(&previous).unwrap());
        projection.process(&TerminalPainter::incremental(&previous, &current).unwrap());
        assert_eq!(projection.screen().contents(), "BEFORE-\u{fffd}-AFTER");
        assert_eq!(projection.screen().cursor_position(), (0, 14));
    }

    #[test]
    fn server_spacing_character_survives_split_differences_followup_and_resize() {
        let initial = TerminalState::new(80, 24).unwrap();
        let line_start = apply(&initial, "\u{0605}".as_bytes());
        assert_eq!(line_start.screen().cursor_position(), (0, 1));
        let after = apply(&line_start, b"-AFTER");
        assert_eq!(after.screen().cell(0, 0).unwrap().contents(), "\u{0605}");
        assert_eq!(after.screen().cell(0, 1).unwrap().contents(), "-");
        assert_eq!(after.screen().cursor_position(), (0, 7));

        let mut projection = vt100::Parser::new(24, 80, 0);
        projection.process(&TerminalPainter::full(&initial).unwrap());
        for (previous, current) in [(&initial, &line_start), (&line_start, &after)] {
            projection.process(&TerminalPainter::incremental(previous, current).unwrap());
            assert_looks_like(current, projection.screen());
        }

        let continued = apply(&after, b"Z");
        assert_eq!(continued.screen().contents(), "\u{0605}-AFTERZ");
        assert_eq!(continued.screen().cursor_position(), (0, 8));
        projection.process(&TerminalPainter::incremental(&after, &continued).unwrap());
        assert_looks_like(&continued, projection.screen());

        let resize = WireHostDifference {
            operations: vec![WireHostOperation {
                host_bytes: None,
                size: Some(WireHostSize {
                    columns: 81,
                    rows: 25,
                }),
                echo_acknowledgement: None,
            }],
        }
        .encode_to_vec();
        let resized = continued
            .apply(&TerminalDifference::decode(&resize).unwrap())
            .unwrap();
        let mut projection = vt100::Parser::new(25, 81, 0);
        projection.process(&TerminalPainter::full(&resized).unwrap());
        assert_looks_like(&resized, projection.screen());
        assert_eq!(resized.screen().cell(0, 0).unwrap().contents(), "\u{0605}");
    }

    #[test]
    fn blink_hidden_and_reverse_video_survive_incremental_and_full_repaint() {
        let initial = TerminalState::new(80, 24).unwrap();
        let active = apply(&initial, b"\x1b[5mB\x1b[8mH\x1b[?5h");
        let full = TerminalPainter::full(&active).unwrap();
        assert!(full.windows(5).any(|bytes| bytes == b"\x1b[?5h"));
        assert_repaints(&active, &full);

        let mut projection = vt100::Parser::new(24, 80, 0);
        projection.process(&TerminalPainter::full(&initial).unwrap());
        projection.process(&TerminalPainter::incremental(&initial, &active).unwrap());
        assert_eq!(
            projection.screen().state_formatted(),
            active.screen().state_formatted()
        );

        let reset = apply(&active, b"\x1b[25m\x1b[28m\x1b[?5lN");
        let incremental = TerminalPainter::incremental(&active, &reset).unwrap();
        assert!(incremental.windows(5).any(|bytes| bytes == b"\x1b[?5l"));
        projection.process(&incremental);
        assert_eq!(
            projection.screen().state_formatted(),
            reset.screen().state_formatted()
        );
        assert_repaints(&reset, &TerminalPainter::full(&reset).unwrap());
    }

    #[test]
    fn sparse_blank_rows_never_confuse_incremental_repaint() {
        let initial = TerminalState::new(40, 20).unwrap();
        let frames = [
            b"\x1b[1;1HTOP\x1b[18;1HLOWER".as_slice(),
            b"\x1b[1;1H   \x1b[10;1HMIDDLE\x1b[18;1Hlower".as_slice(),
            b"\x1b[10;1H      \x1b[3;1HFINAL".as_slice(),
        ];
        let mut previous = initial;
        let mut projection = vt100::Parser::new(20, 40, 0);
        projection.process(&TerminalPainter::full(&previous).unwrap());

        for update in frames {
            let current = apply(&previous, update);
            projection.process(&TerminalPainter::incremental(&previous, &current).unwrap());
            assert_eq!(
                projection.screen().state_formatted(),
                current.screen().state_formatted()
            );
            previous = current;
        }
    }

    #[test]
    fn a_wrapped_line_that_scrolls_keeps_its_start() {
        let previous = apply(
            &TerminalState::new(8, 4).unwrap(),
            b"\x1b[1;7Haaa\x1b[2;4Haaaaba",
        );
        let current = apply(&previous, b"\x1b[4;8Hxy");
        assert_eq!(current.screen().contents(), "a  aaaaba\n       xy");
        let mut projection = vt100::Parser::new(4, 8, 0);
        projection.process(&TerminalPainter::full(&previous).unwrap());
        projection.process(&TerminalPainter::incremental(&previous, &current).unwrap());
        assert_eq!(projection.screen().contents(), current.screen().contents());
    }

    #[test]
    fn size_change_forces_a_self_contained_full_repaint() {
        let previous = apply(&TerminalState::new(80, 24).unwrap(), b"old");
        let resize = WireHostDifference {
            operations: vec![WireHostOperation {
                host_bytes: None,
                size: Some(WireHostSize {
                    columns: 81,
                    rows: 25,
                }),
                echo_acknowledgement: None,
            }],
        }
        .encode_to_vec();
        let current = previous
            .apply(&TerminalDifference::decode(&resize).unwrap())
            .unwrap();
        let incremental = TerminalPainter::incremental(&previous, &current).unwrap();
        assert_eq!(incremental, TerminalPainter::full(&current).unwrap());
        assert_repaints(&current, &incremental);
    }

    #[test]
    fn bounded_output_rejects_oversized_chunks() {
        assert_eq!(
            bounded(vec![0; MAX_OUTPUT_CHUNK_BYTES + 1]),
            Err(PaintError::OutputTooLarge)
        );
    }

    #[test]
    fn links_end_before_the_cursor_moves_and_start_again_after() {
        let output = b"\x1b]8;;https://a\x1b\\ab\x1b[3;1Hc\x1b]8;;\x1b\\\x1b[Kd";
        assert_eq!(
            links_in_runs(output, true),
            b"\x1b]8;;https://a\x1b\\ab\x1b]8;;\x1b\\\x1b[3;1H\x1b]8;;https://a\x1b\\c\x1b]8;;\x1b\\\x1b[Kd"
        );
        assert_eq!(links_in_runs(output, false), b"ab\x1b[3;1Hc\x1b[Kd");
        // Ends with the output, and needs text to start.
        assert_eq!(
            links_in_runs(b"\x1b]8;;https://a\x1b\\x", true),
            b"\x1b]8;;https://a\x1b\\x\x1b]8;;\x1b\\"
        );
        assert_eq!(
            links_in_runs(b"\x1b]8;;https://a\x1b\\\x1b[H", true),
            b"\x1b[H"
        );
    }

    #[test]
    fn too_many_links_are_left_out() {
        // One link, which starts again after every move.
        let mut output = format!("\x1b]8;;https://x/{}\x1b\\", "a".repeat(2000)).into_bytes();
        output.extend(b"x\x1b[C".repeat(MAX_OUTPUT_CHUNK_BYTES / 1000));
        let painted = finished(&output).unwrap();
        assert!(painted.len() <= MAX_OUTPUT_CHUNK_BYTES);
        assert!(!painted.windows(4).any(|bytes| bytes == b"\x1b]8;"));
        assert!(painted.starts_with(b"x\x1b[Cx"));
    }

    #[test]
    fn a_link_reaches_the_terminal_in_both_kinds_of_painting() {
        let start = TerminalState::new(20, 3).unwrap();
        let state = apply(&start, b"a\x1b]8;;https://x\x1b\\link\x1b]8;;\x1b\\");
        for output in [
            TerminalPainter::full(&state).unwrap(),
            TerminalPainter::incremental(&start, &state).unwrap(),
        ] {
            let mut projection = vt100::Parser::new(3, 20, 0);
            projection.process(&output);
            let screen = projection.screen();
            let link = |column| {
                screen
                    .links()
                    .uri(screen.cell(0, column).unwrap().attrs().link)
            };
            assert_eq!(screen.contents(), "alink");
            assert_eq!(
                (link(0), link(1), link(4), link(5)),
                (None, Some("https://x"), Some("https://x"), None)
            );
        }
    }
}
