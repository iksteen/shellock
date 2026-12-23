# Vendored: connectbot/termlib

- Upstream: https://github.com/connectbot/termlib, commit fd428c04a4b1dc47a7b9137bc5a580e35b45c59a (0.4.1-SNAPSHOT), directory `lib/`
- Licence: Apache-2.0

## Local changes

- `lib/build.gradle.kts` replaced: publishing, docs and coverage plugins removed, ABIs limited to those of the app.
- Mouse support:
  - `Terminal.cpp`/`.h`, `TerminalNative.kt`: expose `vterm_mouse_move` and `vterm_mouse_button`.
  - `TerminalEmulator.kt`: `mouseMode`, `dispatchMouseMove`, `dispatchMouseButton`.
  - `TerminalMouse.kt` (new): touch and physical mouse gestures. A tap on a link opens it instead of clicking.
  - `Terminal.kt`: `mouseEnabled` parameter, mouse gestures ahead of the normal ones, wheel of a physical mouse,
    arrow keys for scrolling in full-screen programs without mouse support.
  - `TerminalMouseTest.kt` (new).
- `TerminalEmulator.kt`: `pasteText` removes control characters, which could end a bracketed paste early, and turns
  line ends into carriage returns. `PasteTest.kt` (new).
- `TerminalEmulator.kt`: text from a clipboard request (OSC 52) is not decoded twice. `ClipboardCopyTest.kt` (new).
- `libvterm/src/pen.c`: new default colours also apply to the current and the saved pen. Without this, leaving a
  full-screen program (`?1049l`) brought back libvterm's black background. `DefaultColorsTest.kt` (new).
- `TerminalTextPaint.kt`, `PackedCells.kt`, `Terminal.kt`: `symbolTypeface` parameter, for symbols that Android's fonts
  lack or have only as emoji. `SymbolTypefaceTest.kt` (new).
- OSC 8 links:
  - `OscParser.kt`: a link that wraps covers the rows it wraps over, not only the row where it ends.
  - `libvterm` (`vterm.h`, `state.c`: `vterm_state_get_phantom`) and `Terminal.cpp`: a link that ends or starts on
    the last column of a row covers that column, or starts on the next row.
  - `Terminal.kt`, `TerminalScreenState.kt`, `TerminalReviewLinks.kt`, `TerminalAccessibilityView.kt`:
    `onLinkClick` also gives the text of a link, so that the app can show when it says something else than where it
    leads. Also with a screen reader.
  - Tests in `OscParserTest.kt`, `OscSequenceTest.kt` and `AccessibilityLinksAndTouchTest.kt`.
- Tests that wait for work on other threads give it 30 seconds instead of 5, for busy CI machines:
  `InlineImageRendererTest.kt`, `PipelineThreadingTest.kt`, `TerminalLifetimeTest.kt`.
