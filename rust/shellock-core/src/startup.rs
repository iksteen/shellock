//! Types snippets into a fresh shell, one at a time, each once output has settled.

use std::collections::VecDeque;
use std::time::Duration;

use tokio::time::{Instant, sleep_until};

/// Output must be quiet for this long before the next snippet is typed.
const QUIET: Duration = Duration::from_millis(300);
/// A snippet is typed after this long even if output never settles.
const MAX_WAIT: Duration = Duration::from_secs(3);

pub(crate) struct Startup {
    queue: VecDeque<Vec<u8>>,
    waiting_since: Instant,
    last_output: Option<Instant>,
}

impl Startup {
    pub(crate) fn new(snippets: Vec<String>) -> Self {
        Self {
            queue: snippets.into_iter().map(String::into_bytes).collect(),
            waiting_since: Instant::now(),
            last_output: None,
        }
    }

    /// Restarts the wait, for when the shell only becomes usable later on.
    pub(crate) fn restart(&mut self) {
        self.waiting_since = Instant::now();
        self.last_output = None;
    }

    pub(crate) fn note_output(&mut self) {
        self.last_output = Some(Instant::now());
    }

    /// Resolves with the next snippet when it is time to type it. Never resolves
    /// once all snippets are done. Cancel-safe.
    pub(crate) async fn next(&mut self) -> Vec<u8> {
        if self.queue.is_empty() {
            return std::future::pending().await;
        }
        let latest = self.waiting_since + MAX_WAIT;
        sleep_until(self.last_output.map_or(latest, |at| latest.min(at + QUIET))).await;
        self.restart();
        self.queue.pop_front().unwrap_or_default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test(start_paused = true)]
    async fn waits_for_quiet_and_keeps_order() {
        let mut startup = Startup::new(vec!["a".into(), "b".into()]);
        let begin = Instant::now();
        startup.note_output();
        assert_eq!(startup.next().await, b"a");
        assert_eq!(begin.elapsed(), QUIET);
        // No output after the first snippet: fall back to the maximum wait.
        assert_eq!(startup.next().await, b"b");
        assert_eq!(begin.elapsed(), QUIET + MAX_WAIT);
    }

    #[tokio::test(start_paused = true)]
    async fn never_resolves_without_snippets() {
        let mut startup = Startup::new(vec![]);
        let result = tokio::time::timeout(Duration::from_secs(60), startup.next()).await;
        assert!(result.is_err());
    }
}
