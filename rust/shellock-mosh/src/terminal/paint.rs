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
        bounded(output)
    }

    pub(crate) fn incremental(
        previous: &TerminalState,
        current: &TerminalState,
    ) -> Result<Vec<u8>, PaintError> {
        if previous.screen().size() != current.screen().size() {
            return Self::full(current);
        }
        bounded(clusters::difference(previous.screen(), current.screen()))
    }
}

/// Passes on what a remote program asked to copy. Only of base64 characters, see `vt100`.
pub(crate) fn copy_request(data: &[u8]) -> Vec<u8> {
    [b"\x1b]52;c;", data, b"\x07"].concat()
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
}
