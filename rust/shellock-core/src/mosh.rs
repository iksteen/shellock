//! Mosh sessions: start `mosh-server` over SSH, then continue over UDP.

use std::future::Future;
use std::net::IpAddr;
use std::pin::Pin;
use std::time::Duration;

use mosh_client::{
    Bootstrap, PredictionMode, Session as MoshSession, SessionError, SessionExit,
    SessionReachability, SessionState, SessionTask,
};
use tokio::sync::{mpsc, watch};
use tokio::time::timeout;

use crate::hops::Hop;
use crate::session::{
    CloseReason, Command, ConnectStep, Ended, Events, Secrets, SessionEvent, TerminalSize,
    close_requested, ended,
};
use crate::ssh::{self, CONNECT_TIMEOUT, Connection, SshConfig};
use crate::startup::Startup;

const BOOTSTRAP_OUTPUT_LIMIT: usize = 4096;
/// Tried in order. `mosh-server` only uses them if its own locale is not UTF-8.
const LOCALES: [&str; 2] = ["en_US.UTF-8", "C.UTF-8"];
/// One input command of the mosh client holds at most this much.
const INPUT_CHUNK: usize = 16 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum LocalEcho {
    /// Shows typed text right away when the connection is slow.
    Adaptive,
    Always,
    Never,
}

#[derive(Clone, Debug, uniffi::Record)]
pub struct MoshConfig {
    /// How to run `mosh-server`, for when it is not in the default path.
    pub server_command: Option<String>,
    /// A UDP port or a range such as `60000:60010`. The server chooses if absent.
    pub port_range: Option<String>,
    /// Whether the server listens on all its addresses, or only on the one that SSH uses.
    pub all_addresses: bool,
    /// After how many hours without contact `mosh-server` ends. Its own setting applies if absent.
    pub timeout_hours: Option<u32>,
    /// What to run instead of the login shell, as a line for `sh`.
    pub command: Option<String>,
    pub local_echo: LocalEcho,
}

impl MoshConfig {
    fn prediction(&self) -> PredictionMode {
        match self.local_echo {
            LocalEcho::Adaptive => PredictionMode::Adaptive,
            LocalEcho::Always => PredictionMode::Always,
            LocalEcho::Never => PredictionMode::Never,
        }
    }

    fn server_command(&self, locale: &str) -> Result<String, Ended> {
        let given = |text: &Option<String>| {
            text.as_deref()
                .map(str::trim)
                .filter(|text| !text.is_empty())
                .map(str::to_owned)
        };
        let program = given(&self.server_command).unwrap_or_else(|| "mosh-server".to_owned());
        let mut command = String::new();
        if let Some(hours) = self.timeout_hours {
            // Through `env`, because not every login shell can set a variable for one command.
            let seconds = u64::from(hours) * 3600;
            command = format!("env MOSH_SERVER_NETWORK_TMOUT={seconds} ");
        }
        // `::` takes IPv4 too. Without either option it would be IPv4 only, which is also
        // what mosh-server falls back to on a machine without IPv6.
        let listen = if self.all_addresses { "-i ::" } else { "-s" };
        command.push_str(&format!("{program} new {listen} -c 256 -l LANG={locale}"));
        if let Some(ports) = given(&self.port_range) {
            let valid = ports.split(':').count() <= 2
                && ports.split(':').all(|port| port.parse::<u16>().is_ok());
            if !valid {
                return Err(ended(
                    CloseReason::MoshUnavailable,
                    "the UDP port range is not valid",
                ));
            }
            command.push_str(" -p ");
            command.push_str(&ports);
        }
        if let Some(line) = given(&self.command) {
            // The login shell reads this line first, and must leave the user's alone.
            let quoted = line.replace('\'', r"'\''");
            command.push_str(&format!(" -- sh -c '{quoted}'"));
        }
        Ok(command)
    }
}

/// Mosh reaches the server directly, also when SSH went through jump hosts. So with hops its
/// name must be found from this device too; that is checked before any hop is contacted.
async fn resolve(host: &str, port: u16) -> Result<IpAddr, Ended> {
    let missing = || {
        ended(
            CloseReason::MoshUnavailable,
            format!("mosh reaches {host} directly, but this device cannot find it"),
        )
    };
    timeout(CONNECT_TIMEOUT, tokio::net::lookup_host((host, port)))
        .await
        .map_err(|_| missing())?
        .map_err(|_| missing())?
        .next()
        .map(|address| address.ip().to_canonical())
        .ok_or_else(missing)
}

/// `server`: where the mosh client sends its packets.
async fn bootstrap(
    connection: &Connection,
    config: &MoshConfig,
    server: IpAddr,
) -> Result<Bootstrap, Ended> {
    let mut text = String::new();
    for locale in LOCALES {
        let command = config.server_command(locale)?;
        let output = connection
            .exec(&command, None, BOOTSTRAP_OUTPUT_LIMIT)
            .await?;
        if let Ok(bootstrap) = Bootstrap::parse(server, &output) {
            return Ok(bootstrap);
        }
        text = String::from_utf8_lossy(&output).into_owned();
        if !text.contains("UTF-8") {
            break;
        }
    }
    let detail = if text.contains("not found") || text.contains("No such file") {
        "mosh-server is not installed on the server, or not in its path".to_owned()
    } else {
        let line = text
            .lines()
            .map(str::trim)
            // Never show a line that may contain the session key.
            .find(|line| !line.is_empty() && !line.contains("CONNECT"))
            .unwrap_or("no usable answer");
        format!("mosh-server did not start: {line}")
    };
    Err(ended(CloseReason::MoshUnavailable, detail))
}

/// Commands that arrived before there was a mosh session to give them to.
#[derive(Default)]
struct Early {
    input: Vec<u8>,
    suspended: bool,
    /// The host to follow the server to.
    host: Option<String>,
}

#[allow(clippy::too_many_arguments)]
pub(crate) async fn run(
    ssh_config: SshConfig,
    config: MoshConfig,
    secrets: Secrets,
    hops: Vec<Hop>,
    mut size: TerminalSize,
    snippets: Vec<String>,
    events: Events,
    mut commands: mpsc::UnboundedReceiver<Command>,
    mut close: watch::Receiver<bool>,
) -> Ended {
    let mut early = Early::default();
    let host_events = events.at_hop(hops.len());
    let connect_events = events.clone();
    let connect = async {
        let direct = if hops.is_empty() {
            None
        } else {
            let host = &ssh_config.host;
            let message = format!("Looking up {host}, which mosh reaches directly…");
            host_events.status(ConnectStep::Connect, message).await;
            let address = resolve(host, ssh_config.port).await?;
            let message = format!("Mosh will use {address}");
            host_events.status(ConnectStep::Connect, message).await;
            Some(address)
        };
        let connection = ssh::connect(&ssh_config, secrets, hops, None, &connect_events).await?;
        host_events
            .status(ConnectStep::Mosh, "Starting mosh-server…")
            .await;
        let bootstrap = match direct.or(connection.peer) {
            Some(server) => bootstrap(&connection, &config, server).await,
            None => Err(ended(CloseReason::Protocol, "no address for mosh")),
        };
        connection.disconnect().await;
        bootstrap
    };
    tokio::pin!(connect);
    let bootstrap = loop {
        tokio::select! {
            // First, because closing also cancels a pending question.
            biased;
            () = close_requested(&mut close) => return ended(CloseReason::LocalClose, ""),
            result = &mut connect => match result {
                Ok(bootstrap) => break bootstrap,
                Err(reason) => return reason,
            },
            Some(command) = commands.recv() => match command {
                Command::Write(data) => early.input.extend(data),
                Command::Resize(new) => size = new,
                Command::Suspend(reply) => {
                    early.suspended = true;
                    let _ = reply.send(None);
                }
                Command::Resume => early.suspended = false,
                Command::Follow(host) => early.host = Some(host),
                Command::NetworkChanged | Command::OpenFiles(_) => {}
            },
        }
    };

    let server = bootstrap.server_addr();
    host_events
        .status(
            ConnectStep::Mosh,
            format!("Waiting for mosh on UDP port {}…", server.port()),
        )
        .await;
    let connected = MoshSession::connect_with_prediction_mode(
        bootstrap,
        size.columns,
        size.rows,
        config.prediction(),
    )
    .await;
    match connected {
        Ok((session, task)) => {
            let (reason, detail) =
                drive(session, task, early, snippets, events, commands, close).await;
            if detail == TIMED_OUT {
                let detail = format!(
                    "no answer from {} on UDP port {}; a firewall may be blocking it",
                    server.ip(),
                    server.port()
                );
                return ended(reason, detail);
            }
            (reason, detail)
        }
        Err(error) => describe(error),
    }
}

pub(crate) async fn restore(
    snapshot: Vec<u8>,
    config: MoshConfig,
    host: Option<String>,
    size: TerminalSize,
    events: Events,
    commands: mpsc::UnboundedReceiver<Command>,
    close: watch::Receiver<bool>,
) -> Ended {
    let snapshot = zeroize::Zeroizing::new(snapshot);
    match MoshSession::restore(&snapshot, config.prediction()).await {
        Ok((session, task)) => {
            let _ = session.resize(size.columns, size.rows).await;
            drive(
                session,
                task,
                Early {
                    host,
                    ..Early::default()
                },
                Vec::new(),
                events,
                commands,
                close,
            )
            .await
        }
        Err(_) if *close.borrow() => unconfirmed(),
        Err(error) => describe(error),
    }
}

fn unconfirmed() -> Ended {
    ended(
        CloseReason::LocalCloseUnconfirmed,
        "mosh-server did not confirm the end of the session and may still be running",
    )
}

type Lookup = Pin<Box<dyn Future<Output = Vec<IpAddr>> + Send>>;

/// How long the end of a session waits for a lookup.
const LAST_LOOKUP: Duration = Duration::from_secs(2);

/// The addresses of `host`, or none. Tries a few times: right after a change of network, names
/// often cannot be looked up yet.
fn find(host: String) -> Lookup {
    Box::pin(async move {
        for attempt in 0..4 {
            tokio::time::sleep(Duration::from_secs(attempt)).await;
            let answer = timeout(CONNECT_TIMEOUT, tokio::net::lookup_host((&*host, 0))).await;
            if let Ok(Ok(addresses)) = answer {
                let mut found = Vec::new();
                for address in addresses.map(|address| address.ip().to_canonical()) {
                    if !found.contains(&address) {
                        found.push(address);
                    }
                }
                return found;
            }
        }
        Vec::new()
    })
}

const TIMED_OUT: &str = "timed out";

fn describe(error: SessionError) -> Ended {
    match error {
        SessionError::ConnectionTimeout => ended(CloseReason::Network, TIMED_OUT),
        SessionError::Io(kind) => ended(CloseReason::Network, kind.to_string()),
        other => ended(CloseReason::Protocol, other.to_string()),
    }
}

async fn drive(
    mut session: MoshSession,
    task: SessionTask,
    early: Early,
    snippets: Vec<String>,
    events: Events,
    mut commands: mpsc::UnboundedReceiver<Command>,
    mut close: watch::Receiver<bool>,
) -> Ended {
    let mut reachability = session.subscribe_reachability();
    let mut reachable = true;
    let mut connected = false;
    let mut closing = false;
    let mut startup = Startup::new(snippets);
    let Early {
        input: early_input,
        suspended: mut suspend_when_connected,
        host,
    } = early;
    let mut lookup = host.map(find);
    let task = tokio::spawn(task.run());
    send_input(&session, early_input).await;

    loop {
        if !connected && session.state() == SessionState::Active {
            connected = true;
            startup.restart();
            events.send(SessionEvent::Connected).await;
            if suspend_when_connected {
                let _ = session.suspend().await;
            }
        }
        // Sending to the session fails only when it has ended, and then the output
        // ends as well.
        tokio::select! {
            output = session.next_output() => match output {
                Some(data) => {
                    startup.note_output();
                    events.output(data).await;
                }
                None => break,
            },
            Some(changed) = reachability.changed() => {
                let now = matches!(
                    changed,
                    SessionReachability::Responsive | SessionReachability::AwaitingPeer
                );
                if now != reachable {
                    reachable = now;
                    events.send(SessionEvent::Reachable { reachable }).await;
                }
            }
            snippet = startup.next(), if connected => send_input(&session, snippet).await,
            addresses = async { lookup.as_mut().expect("checked").await }, if lookup.is_some() => {
                lookup = None;
                let _ = session.move_to(addresses).await;
                if closing {
                    session.close();
                }
            }
            () = close_requested(&mut close), if !closing => {
                closing = true;
                // The server must hear of it, so first find out where it is.
                match lookup.take() {
                    Some(running) => lookup = Some(Box::pin(async move {
                        timeout(LAST_LOOKUP, running).await.unwrap_or_default()
                    })),
                    None => session.close(),
                }
            }
            Some(command) = commands.recv() => match command {
                Command::Write(data) => send_input(&session, data).await,
                Command::Resize(size) => {
                    let _ = session.resize(size.columns, size.rows).await;
                }
                Command::NetworkChanged => {
                    let _ = session.rebind().await;
                }
                Command::Follow(host) if !closing => lookup = Some(find(host)),
                Command::Follow(_) | Command::OpenFiles(_) => {}
                Command::Resume => {
                    suspend_when_connected = false;
                    let _ = session.resume().await;
                }
                Command::Suspend(reply) => {
                    suspend_when_connected = !connected;
                    let snapshot = if connected {
                        session.suspend().await.ok().flatten()
                    } else {
                        None
                    };
                    let _ = reply.send(snapshot.map(|bytes| bytes.to_vec()));
                }
            },
        }
    }
    match task.await {
        Ok(Ok(SessionExit::RemoteClosed)) => ended(CloseReason::RemoteExit, ""),
        Ok(Ok(SessionExit::LocalClosed)) => ended(CloseReason::LocalClose, ""),
        _ if closing => unconfirmed(),
        Ok(Ok(_)) => ended(CloseReason::LocalClose, ""),
        Ok(Err(error)) => describe(error),
        Err(_) => ended(CloseReason::Protocol, "internal error in the mosh session"),
    }
}

async fn send_input(session: &MoshSession, data: Vec<u8>) {
    for chunk in data.chunks(INPUT_CHUNK) {
        if session.send_input(chunk.to_vec()).await.is_err() {
            return;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const PLAIN: MoshConfig = MoshConfig {
        server_command: None,
        port_range: None,
        all_addresses: false,
        timeout_hours: None,
        command: None,
        local_echo: LocalEcho::Adaptive,
    };

    #[test]
    fn asks_for_nothing_special_by_default() {
        assert_eq!(
            PLAIN.server_command("C.UTF-8").unwrap(),
            "mosh-server new -s -c 256 -l LANG=C.UTF-8"
        );
        let blank = MoshConfig {
            server_command: Some(" ".to_owned()),
            port_range: Some(String::new()),
            command: Some(" ".to_owned()),
            ..PLAIN
        };
        assert_eq!(
            blank.server_command("C.UTF-8").unwrap(),
            PLAIN.server_command("C.UTF-8").unwrap()
        );
    }

    #[test]
    fn passes_all_options_on() {
        let config = MoshConfig {
            server_command: Some("~/bin/mosh-server".to_owned()),
            port_range: Some("60000:60010".to_owned()),
            all_addresses: true,
            timeout_hours: Some(168),
            command: Some("echo 'a b' && tmux new -A -s main".to_owned()),
            ..PLAIN
        };
        assert_eq!(
            config.server_command("C.UTF-8").unwrap(),
            "env MOSH_SERVER_NETWORK_TMOUT=604800 ~/bin/mosh-server new -i :: -c 256 \
             -l LANG=C.UTF-8 -p 60000:60010 \
             -- sh -c 'echo '\\''a b'\\'' && tmux new -A -s main'"
        );
    }
}
