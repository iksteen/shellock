//! Adds a public key to an account, like `ssh-copy-id`.

use std::time::Duration;

use russh::keys::PublicKey;
use tokio::time::timeout;

use crate::hops::Hop;
use crate::session::{CloseReason, ConnectStep, Ended, Events, Secrets, SessionEvent, ended};
use crate::ssh::{self, SshConfig};

const OUTPUT_LIMIT: usize = 4096;
const TIMEOUT: Duration = Duration::from_secs(30);

const ADDED: &str = "shellock:added";
const PRESENT: &str = "shellock:present";

/// Reads the key from its input, so that nothing in it can be taken for a command. Wrapped
/// in `sh`, because the login shell may have another syntax. Only ever appends: the file may
/// be a symbolic link, and losing a line could lock the user out.
const SCRIPT: &str = r#"exec sh -c '
umask 077
cd "$HOME" && IFS= read -r key || exit 1
blob=${key#* }
blob=${blob%% *}
file=.ssh/authorized_keys
mkdir -p .ssh || exit 1
if [ -f "$file" ] && grep -v "^[[:space:]]*#" "$file" | grep -qF -e "$blob"; then
  echo shellock:present
  exit 0
fi
if [ -s "$file" ] && [ -n "$(tail -c 1 "$file")" ]; then
  echo >> "$file" || exit 1
fi
printf "%s\n" "$key" >> "$file" || exit 1
if command -v restorecon > /dev/null 2>&1; then
  restorecon -F .ssh "$file" > /dev/null 2>&1
fi
echo shellock:added
'"#;

pub(crate) async fn run(
    config: SshConfig,
    secrets: Secrets,
    hops: Vec<Hop>,
    public_key: &str,
    events: Events,
) -> Ended {
    let line = public_key.trim();
    // Anything else could add more than this key.
    let key = match PublicKey::from_openssh(line) {
        Ok(key) if !line.chars().any(char::is_control) => key,
        _ => return ended(CloseReason::Protocol, "this is not a public key"),
    };
    let host_events = events.at_hop(hops.len());
    let connection = match ssh::connect(&config, secrets, hops, Some(&key), &events).await {
        Ok(connection) => connection,
        Err(reason) => return reason,
    };
    host_events
        .status(
            ConnectStep::Install,
            "Adding the key to ~/.ssh/authorized_keys…",
        )
        .await;
    let input = format!("{line}\n").into_bytes();
    let result = timeout(TIMEOUT, connection.exec(SCRIPT, Some(input), OUTPUT_LIMIT)).await;
    let output = match result {
        Ok(Ok(output)) => output,
        Ok(Err(reason)) => return reason,
        Err(_) => return ended(CloseReason::Protocol, "the server did not answer in time"),
    };
    let text = String::from_utf8_lossy(&output);
    let mut lines = text.lines().map(str::trim).filter(|line| !line.is_empty());
    // Login scripts may print something too.
    let already = match lines.clone().find(|line| [ADDED, PRESENT].contains(line)) {
        Some(answer) => answer == PRESENT,
        None => {
            let line = lines.next().unwrap_or("the server gave no reason");
            let line: String = line.chars().filter(|c| !c.is_control()).take(200).collect();
            return ended(
                CloseReason::Protocol,
                format!("the key could not be added: {line}"),
            );
        }
    };
    // The server may ignore the file, for example because of its permissions.
    host_events
        .status(
            ConnectStep::Install,
            "Asking the server whether it accepts the key…",
        )
        .await;
    let accepted = timeout(TIMEOUT, connection.accepts(&config, key))
        .await
        .unwrap_or(None);
    connection.disconnect().await;
    events
        .send(SessionEvent::KeyInstalled { already, accepted })
        .await;
    ended(CloseReason::LocalClose, "")
}
