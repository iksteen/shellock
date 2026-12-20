//! A serializable picture of a Session at rest.
//!
//! **A snapshot is single-use.** It holds the session key and the next packet
//! sequence number, which is the encryption nonce. Restoring it twice, or
//! restoring it while the original Session still runs, would reuse nonces and
//! break AES-OCB. Callers must durably delete it before they restore or resume.

use std::collections::BTreeMap;
use std::net::SocketAddr;

use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

use crate::limits::DECODED_KEY_BYTES;
use crate::packet::ReplayWindow;
use crate::synchronization::SynchronizationState;
use crate::terminal::TerminalState;

use super::client_history::ClientHistory;

const FORMAT_VERSION: u8 = 1;

/// Added to the sequence number on restore. Snapshots are taken at rest, so this
/// is only a second guard, in case packets were sent after one was taken.
pub(super) const RESTORE_SEQUENCE_GAP: u64 = 1 << 20;

#[derive(Serialize, Deserialize)]
pub(super) struct Snapshot {
    pub(super) server_addr: SocketAddr,
    pub(super) key: [u8; DECODED_KEY_BYTES],
    pub(super) next_sequence: u64,
    pub(super) next_fragment_identifier: u64,
    pub(super) replay: ReplayWindow,
    pub(super) synchronization: SynchronizationState,
    pub(super) client_history: ClientHistory,
    pub(super) terminal_states: BTreeMap<u64, TerminalState>,
}

impl Drop for Snapshot {
    fn drop(&mut self) {
        zeroize::Zeroize::zeroize(&mut self.key);
    }
}

impl Snapshot {
    pub(super) fn encode(&self) -> Option<Zeroizing<Vec<u8>>> {
        postcard::to_stdvec(&(FORMAT_VERSION, self))
            .ok()
            .map(Zeroizing::new)
    }

    pub(super) fn decode(bytes: &[u8]) -> Option<Self> {
        let (version, rest) = postcard::take_from_bytes::<u8>(bytes).ok()?;
        if version != FORMAT_VERSION {
            return None;
        }
        let snapshot: Self = postcard::from_bytes(rest).ok()?;
        // The only reference every restored Session needs to make progress.
        snapshot
            .terminal_states
            .contains_key(&snapshot.synchronization.remote_latest())
            .then_some(snapshot)
    }
}
